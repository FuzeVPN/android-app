import 'dart:async';
import 'dart:convert';
import 'dart:io' hide BytesBuilder;
import 'dart:typed_data';

import 'api_exception.dart';
import 'api_socket_open.dart';
import 'connection_timing.dart';
import 'hedged_http_open.dart';

/// A small injectable HTTP request type so API tests do not need a live server
/// or an additional package.
class ApiHttpRequest {
  ApiHttpRequest({
    required this.method,
    required this.uri,
    required Map<String, String> headers,
    this.body,
    this.ipv4Only = false,
  }) : headers = Map<String, String>.unmodifiable(headers);

  final String method;
  final Uri uri;
  final Map<String, String> headers;
  final String? body;

  /// The request must reach the API over IPv4: the service reads the public
  /// IPv4 it comes from (SmartDNS). The owned HTTPS transport then uses only
  /// the IPv4 addresses of the host, on a new connection each time.
  final bool ipv4Only;
}

/// A fully read HTTP response. Its body must only be used by `ApiClient` while
/// parsing a documented public response shape; it is never placed in errors.
class ApiHttpResponse {
  ApiHttpResponse({
    required this.statusCode,
    required Map<String, String> headers,
    required this.body,
  }) : headers = Map<String, String>.unmodifiable(
         headers.map(
           (String key, String value) =>
               MapEntry<String, String>(key.toLowerCase(), value),
         ),
       );

  final int statusCode;
  final Map<String, String> headers;
  final String body;

  String? header(String name) => headers[name.toLowerCase()];
}

/// Injectable transport. Its implementation must never log request bodies or
/// response bodies because they can carry sessions and VPN activation material.
abstract class ApiHttpTransport {
  Future<ApiHttpResponse> send(ApiHttpRequest request);

  /// The route to the API changed (a VPN tunnel came up, moved or stopped):
  /// the next requests open new connections. Requests under way still end on
  /// their own.
  void renewConnections() {}

  void close() {}
}

/// One client of [IoApiHttpTransport] with the requests that use it.
class _KeptClient {
  _KeptClient(this.client);

  final HttpClient client;
  int requests = 0;
  bool retired = false;

  /// Closing a client also cancels the connections it is opening, so a
  /// retired one is closed only once no request uses it.
  void closeIfUnused() {
    if (retired && requests == 0) client.close();
  }
}

/// Dart IO transport used on Android. No third-party HTTP library is required.
class IoApiHttpTransport extends ApiHttpTransport {
  /// The owned default client uses cancellable sockets with platform TLS and
  /// environment proxy routing. An injected client keeps its factory, proxy and
  /// trust settings; its connector must provide cancellation of pending TLS.
  IoApiHttpTransport({
    HttpClient? client,
    this.requestTimeout = const Duration(seconds: 20),
    HedgedHttpOpen? opener,
  }) : _ownsClient = client == null,
       _client = client ?? (HttpClient()..connectionFactory = openApiSocket),
       _opener = opener ?? const HedgedHttpOpen() {
    // Also bound the IO client's TCP wait. The owned socket factory closes a
    // retained raw socket when TLS is still pending; connectionTimeout alone
    // cannot reliably cancel that phase in the SDK.
    final Duration? existingTimeout = _client.connectionTimeout;
    if (existingTimeout == null || existingTimeout > requestTimeout) {
      _client.connectionTimeout = requestTimeout;
    }
  }

  static const int _maximumResponseBytes = 1024 * 1024;

  final HttpClient _client;
  final bool _ownsClient;
  final Map<String, _KeptClient> _ownedHttpsClients = {};
  final Set<_KeptClient> _retiredClients = {};
  var _closed = false;
  final HedgedHttpOpen _opener;
  final Duration requestTimeout;

  /// The client of a new connection for [uri], counted in [used] until its
  /// request ends.
  HttpClient _clientFor(
    Uri uri, {
    required bool ipv4Only,
    required Set<_KeptClient> used,
  }) {
    if (_closed) throw const HttpException('API transport closed');
    if (!_ownsClient || uri.scheme != 'https') return _client;
    final configuration = HttpClient.findProxyFromEnvironment(uri);
    // IPv4-only requests have their own client: a kept-alive connection of
    // the other one may be an IPv6 connection.
    final key = ipv4Only ? 'ipv4 $configuration' : configuration;
    final kept = _ownedHttpsClients.putIfAbsent(key, () {
      // The raw factory performs the configured proxy route and CONNECT.
      // Disabling the SDK's second CONNECT does not bypass the network proxy.
      return _KeptClient(
        HttpClient()
          ..findProxy = ((_) => 'DIRECT')
          ..connectionFactory = ((target, _, _) =>
              openApiSocketWithProxyConfiguration(
                target,
                configuration,
                ipv4Only: ipv4Only,
              ))
          ..connectionTimeout = requestTimeout,
      );
    });
    if (used.add(kept)) kept.requests++;
    return kept.client;
  }

  void _release(Set<_KeptClient> used) {
    for (final kept in used) {
      kept.requests--;
      kept.closeIfUnused();
      if (kept.requests == 0) _retiredClients.remove(kept);
    }
  }

  /// A kept-alive connection opened before a tunnel change is silently dead
  /// after it: Android sends its packets another way, and a request on it
  /// would wait for the whole deadline.
  @override
  void renewConnections() {
    for (final kept in _ownedHttpsClients.values) {
      kept.retired = true;
      kept.closeIfUnused();
      if (kept.requests > 0) _retiredClients.add(kept);
    }
    _ownedHttpsClients.clear();
  }

  @override
  Future<ApiHttpResponse> send(ApiHttpRequest request) async {
    final Stopwatch elapsed = Stopwatch()..start();
    HttpClientRequest? selectedRequest;
    final primaryOpening = ApiSocketOpenAttempt();
    final alternateOpening = ApiSocketOpenAttempt();
    StreamIterator<List<int>>? responseBody;
    // A non-2xx response whose headers arrived before the deadline, without
    // its body: what is returned when that body cannot be read in time.
    ApiHttpResponse? withoutBody;
    var expired = false;
    final Set<_KeptClient> usedClients = {};
    // Diagnostics only: the address family of the selected connection.
    String? openedFamily;

    bool deadlineReached() => expired || elapsed.elapsed >= requestTimeout;

    void checkDeadline() {
      if (deadlineReached()) {
        expired = true;
        throw TimeoutException('HTTP request deadline exceeded');
      }
    }

    void cancelBody() {
      final StreamIterator<List<int>>? iterator = responseBody;
      responseBody = null;
      if (iterator != null) {
        // abort() cannot stop a body once the response headers have arrived.
        // Observe cleanup errors without extending the request deadline.
        unawaited(iterator.cancel().then<void>((_) {}, onError: (Object _) {}));
      }
    }

    void cancelPending() {
      primaryOpening.cancel();
      alternateOpening.cancel();
      try {
        selectedRequest?.abort();
      } catch (_) {
        // Cleanup must not replace the public failure.
      }
      cancelBody();
    }

    Future<HttpClientRequest> open(ApiSocketOpenAttempt attempt) async {
      try {
        // The second opening asks again: the first one's client may have been
        // retired meanwhile.
        return await attempt.run(
          () => _clientFor(
            request.uri,
            ipv4Only: request.ipv4Only,
            used: usedClients,
          ).openUrl(request.method, request.uri),
        );
      } finally {
        attempt.release();
      }
    }

    Future<ApiHttpResponse> perform() async {
      var succeeded = false;
      try {
        checkDeadline();
        final HttpClientRequest outgoing = await ConnectionTiming.measure(
          'http.open',
          () => _opener.open<HttpClientRequest>(
            primary: () => open(primaryOpening),
            alternate: () => open(alternateOpening),
            cancelPrimary: primaryOpening.cancel,
            cancelAlternate: alternateOpening.cancel,
            abort: (HttpClientRequest pending) => pending.abort(),
            timeout: requestTimeout - elapsed.elapsed,
            errorRank: _openingRank,
          ),
        );
        selectedRequest = outgoing;
        openedFamily = _connectionFamily(outgoing);
        // Control-plane credentials and response budgets belong to the API
        // origin. Implicit redirects can copy custom authentication headers
        // elsewhere and drain intermediate bodies outside our byte limit.
        outgoing.followRedirects = false;
        // A connection stays on the network it was opened on: kept alive, it
        // would show the service the address of the network left since.
        if (request.ipv4Only) outgoing.persistentConnection = false;
        // A late connection must never send headers or a business request.
        checkDeadline();
        request.headers.forEach((String name, String value) {
          outgoing.headers.set(name, value);
        });
        final String? body = request.body;
        if (body != null) {
          outgoing.add(utf8.encode(body));
        }
        checkDeadline();
        final HttpClientResponse incoming = await ConnectionTiming.measure(
          'http.response',
          outgoing.close,
        );
        ConnectionTiming.event('http.response', status: incoming.statusCode);
        // Only a 2xx body can carry a business payload, so it stays strict.
        // Any other body is at most an error envelope: when it cannot be
        // decoded, exceeds the byte budget, breaks its framing, loses its
        // connection or is still pending at the deadline, a response whose
        // headers arrived in time keeps its status and Retry-After.
        final int status = incoming.statusCode;
        final bool payload = status >= 200 && status < 300;
        final Map<String, String> headers = <String, String>{};
        incoming.headers.forEach((String name, List<String> values) {
          headers[name] = values.join(',');
        });
        if (!payload && !deadlineReached()) {
          withoutBody = ApiHttpResponse(
            statusCode: status,
            headers: headers,
            body: '',
          );
        }
        List<int> bytes;
        try {
          bytes = await ConnectionTiming.measure('http.body', () async {
            final StreamIterator<List<int>> iterator = StreamIterator(incoming);
            responseBody = iterator;
            // Start listening even if headers arrive after expiration so cancel
            // also releases that late response stream.
            final Future<bool> firstChunk = iterator.moveNext();
            if (deadlineReached()) {
              expired = true;
              cancelPending();
            }
            final received = BytesBuilder();
            var hasChunk = await firstChunk;
            while (hasChunk) {
              checkDeadline();
              final List<int> chunk = iterator.current;
              if (received.length + chunk.length > _maximumResponseBytes) {
                // A 2xx payload must be complete. Any other body is at most
                // an error envelope: stop reading at the budget (also after
                // decompression) and keep the status and headers without it.
                if (payload) throw ApiProtocolException(statusCode: status);
                cancelBody();
                return const <int>[];
              }
              received.add(chunk);
              hasChunk = await iterator.moveNext();
            }
            checkDeadline();
            return received.takeBytes();
          });
        } on FormatException {
          // The SDK could not undo the announced Content-Encoding.
          if (payload) throw ApiProtocolException(statusCode: status);
          bytes = const <int>[];
        } on IOException {
          // Truncated body, broken chunked framing or closed connection.
          if (withoutBody == null) rethrow;
          cancelBody();
          bytes = const <int>[];
        } on TimeoutException {
          if (withoutBody == null) rethrow;
          cancelBody();
          bytes = const <int>[];
        }
        String text;
        try {
          text = utf8.decode(bytes);
        } on FormatException {
          if (payload) throw ApiProtocolException(statusCode: status);
          text = utf8.decode(bytes, allowMalformed: true);
        }
        final ApiHttpResponse response = ApiHttpResponse(
          statusCode: status,
          headers: headers,
          body: text,
        );
        if (withoutBody == null) checkDeadline();
        succeeded = true;
        return response;
      } finally {
        if (!succeeded) cancelPending();
      }
    }

    try {
      return await perform().timeout(
        requestTimeout - elapsed.elapsed,
        onTimeout: () {
          expired = true;
          cancelPending();
          final ApiHttpResponse? response = withoutBody;
          if (response != null) return response;
          throw TimeoutException('HTTP request deadline exceeded');
        },
      );
    } on ApiFailure {
      rethrow;
    } on TimeoutException {
      throw const ApiNetworkException(code: 'network_timeout');
    } on FormatException {
      throw const ApiProtocolException();
    } catch (error) {
      if (!isApiTransportError(error)) {
        throw const ApiNetworkException(stage: 'client');
      }
      // An opening reports the layer it reached; any later failure is HTTP.
      if (selectedRequest != null) {
        throw ApiNetworkException(stage: 'http', family: openedFamily);
      }
      throw apiSocketOpenFailure(error) ?? const ApiNetworkException();
    } finally {
      _release(usedClients);
    }
  }

  @override
  void close() {
    _closed = true;
    _client.close(force: true);
    for (final kept in [..._ownedHttpsClients.values, ..._retiredClients]) {
      kept.client.close(force: true);
    }
    _ownedHttpsClients.clear();
    _retiredClients.clear();
  }
}

/// Only a socket, IO or timeout failure is a network failure. Anything else,
/// a Dart Error in particular, is a client defect and must not look like one.
bool isApiTransportError(Object error) =>
    error is IOException || error is OSError || error is TimeoutException;

/// When both hedged openings fail, the one that went furthest is reported.
int _openingRank(Object error) => switch (apiSocketOpenFailure(error)?.stage) {
  'tls' => 3,
  'connect' => 2,
  'dns' => 1,
  _ => 0,
};

/// Address family of an opened request, or `null` when it has no socket.
String? _connectionFamily(HttpClientRequest request) {
  try {
    return apiAddressFamily(request.connectionInfo?.remoteAddress);
  } catch (_) {
    return null;
  }
}
