import 'dart:io';

import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/core/api_client.dart';
import 'package:fuzevpn_android/core/update_network.dart';

const _device = MethodChannel('com.fuzevpn/device');

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  tearDown(() => messenger.setMockMethodCallHandler(_device, null));

  test(
    'only a plain yes of Android says that the network may be cut',
    () async {
      expect(await UpdateNetwork.maybeCut(), isFalse, reason: 'no channel');
      await UpdateNetwork.answered();
      for (final (answer, expected) in [
        (true, true),
        (false, false),
        (null, false),
      ]) {
        messenger.setMockMethodCallHandler(_device, (call) async {
          expect(call.method, 'networkMaybeCut');
          expect(call.arguments, isNull);
          return answer;
        });
        expect(await UpdateNetwork.maybeCut(), expected);
      }
      messenger.setMockMethodCallHandler(
        _device,
        (call) async => throw PlatformException(code: 'refused'),
      );
      expect(await UpdateNetwork.maybeCut(), isFalse);
      await UpdateNetwork.answered();
    },
  );

  test(
    'the first answer of a server is reported, once, whatever it says',
    () async {
      final inner = _Transport();
      var reported = 0;
      final transport = AnswerReportingTransport(
        inner,
        onAnswer: () async => reported++,
      );
      final request = ApiHttpRequest(
        method: 'GET',
        uri: Uri.parse('https://api.example.test/v1/me'),
        headers: const {},
      );
      // No answer: a network that is cut looks like this.
      await expectLater(
        transport.send(request),
        throwsA(isA<ApiNetworkException>()),
      );
      expect(reported, 0);
      expect(transport.answered.value, isFalse);
      var told = 0;
      transport.answered.addListener(() => told++);
      inner.answer = ApiHttpResponse(
        statusCode: 503,
        headers: const {},
        body: '',
      );
      expect((await transport.send(request)).statusCode, 503);
      expect((await transport.send(request)).statusCode, 503);
      expect(reported, 1);
      expect(transport.answered.value, isTrue);
      expect(told, 1);
      transport
        ..renewConnections()
        ..close();
      expect(inner.calls, ['send', 'send', 'send', 'renew', 'close']);
    },
  );

  // Filtered once connected, or answered by something that is not the API: a
  // network that Android keeps from the app lets nothing back at all.
  test('a failure that something answered is reported as well', () async {
    for (final (failure, answered) in <(Exception, bool)>[
      (const ApiNetworkException(stage: 'tls'), true),
      (const ApiNetworkException(stage: 'http'), true),
      (const ApiProtocolException(), true),
      (const ApiNetworkException(stage: 'dns'), false),
      (const ApiNetworkException(stage: 'connect'), false),
      (const ApiNetworkException(stage: 'client'), false),
      (const ApiNetworkException(code: 'network_timeout'), false),
    ]) {
      var reported = 0;
      final transport = AnswerReportingTransport(
        _Transport()..failure = failure,
        onAnswer: () async => reported++,
      );
      final request = ApiHttpRequest(
        method: 'GET',
        uri: Uri.parse('https://api.example.test/v1/me'),
        headers: const {},
      );
      await expectLater(transport.send(request), throwsA(same(failure)));
      expect(reported, answered ? 1 : 0, reason: '$failure');
    }
  });

  test('the app reports the answers of its API', () {
    final app = File('lib/app.dart').readAsStringSync();
    for (final part in [
      'final transport = AnswerReportingTransport(IoApiHttpTransport());',
      'transport: transport,',
      'apiAnswered: transport.answered,',
    ]) {
      expect(app, contains(part));
    }
  });

  test('without a callback, Android keeps the report', () async {
    final calls = <String>[];
    messenger.setMockMethodCallHandler(_device, (call) async {
      calls.add(call.method);
      return null;
    });
    final transport = AnswerReportingTransport(
      _Transport()
        ..answer = ApiHttpResponse(
          statusCode: 200,
          headers: const {},
          body: '{}',
        ),
    );
    await transport.send(
      ApiHttpRequest(
        method: 'GET',
        uri: Uri.parse('https://api.example.test/v1/me'),
        headers: const {},
      ),
    );
    await Future<void>.delayed(Duration.zero);
    expect(calls, ['networkAnswered']);
  });
}

class _Transport extends ApiHttpTransport {
  final calls = <String>[];
  ApiHttpResponse? answer;
  Exception failure = const ApiNetworkException();

  @override
  Future<ApiHttpResponse> send(ApiHttpRequest request) async {
    calls.add('send');
    return answer ?? (throw failure);
  }

  @override
  void renewConnections() => calls.add('renew');

  @override
  void close() => calls.add('close');
}
