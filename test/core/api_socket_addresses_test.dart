// The IPv4-only requests connect to the addresses of the API host themselves:
// one that never answers must not hide the next ones, and nothing may stay
// open once one of them won or the opening was cancelled.
import 'dart:async';
import 'dart:io';

import 'package:flutter_test/flutter_test.dart';
import 'package:fuzevpn_android/core/api_socket_open.dart';

final _first = InternetAddress('192.0.2.1');
final _second = InternetAddress('192.0.2.2');
final _third = InternetAddress('192.0.2.3');

/// Connections decided by the test, one per address.
class _Network {
  final started = <String>[];
  final cancelled = <String>[];
  final _sockets = <String, Completer<RawSocket>>{};

  Future<RawConnection> connect(InternetAddress address, int port) async {
    final String name = address.address;
    started.add(name);
    final socket = _sockets[name] ??= Completer<RawSocket>();
    return (socket: socket.future, cancel: () => cancelled.add(name));
  }

  void answer(InternetAddress address, RawSocket socket) =>
      (_sockets[address.address] ??= Completer()).complete(socket);

  void refuse(InternetAddress address, String message) {
    final socket = _sockets[address.address] ??= Completer();
    socket.future.ignore();
    socket.completeError(SocketException(message, address: address));
  }
}

class _Socket extends Fake implements RawSocket {
  bool closed = false;
  @override
  Future<RawSocket> close() async {
    closed = true;
    return this;
  }
}

void main() {
  const soon = Duration(seconds: 2);

  test('an address that never answers is joined by the next one', () async {
    final network = _Network();
    final socket = _Socket();
    network.answer(_second, socket);
    final task = connectToFirstAddress(
      [_first, _second, _third],
      443,
      startConnect: network.connect,
    );
    expect(await task.socket.timeout(soon), same(socket));
    expect(network.started, [_first.address, _second.address]);
    expect(network.cancelled, [_first.address]);
    expect(socket.closed, isFalse);

    // The abandoned address answers after all: its socket is closed.
    final late = _Socket();
    network.answer(_first, late);
    await Future<void>.delayed(const Duration(milliseconds: 400));
    expect(late.closed, isTrue);
    expect(socket.closed, isFalse);
    expect(network.started, hasLength(2));
  });

  test('a refusal starts the next address at once, and an address still '
      'silent can win', () async {
    final network = _Network();
    final socket = _Socket();
    final task = connectToFirstAddress(
      [_first, _second, _third],
      443,
      startConnect: network.connect,
    );
    await Future<void>.delayed(const Duration(milliseconds: 350));
    expect(network.started, [_first.address, _second.address]);
    network.refuse(_second, 'refused');
    await pumpEventQueue();
    expect(network.started, hasLength(3));
    network.answer(_first, socket);
    expect(await task.socket.timeout(soon), same(socket));
    expect(network.cancelled, [_third.address]);
  });

  test('when every address refuses, the last refusal is reported', () async {
    final network = _Network()
      ..refuse(_first, 'first')
      ..refuse(_second, 'second');
    await expectLater(
      connectToFirstAddress(
        [_first, _second],
        443,
        startConnect: network.connect,
      ).socket.timeout(soon),
      throwsA(
        isA<SocketException>().having((e) => e.message, 'message', 'second'),
      ),
    );
  });

  test('a cancellation reaches every address and starts no other', () async {
    final network = _Network();
    final task = connectToFirstAddress(
      [_first, _second, _third],
      443,
      startConnect: network.connect,
    );
    final cancelled = expectLater(
      task.socket.timeout(soon),
      throwsA(isA<SocketException>()),
    );
    await Future<void>.delayed(const Duration(milliseconds: 350));
    task.cancel();
    await cancelled;
    await Future<void>.delayed(const Duration(milliseconds: 400));
    expect(network.started, [_first.address, _second.address]);
    expect(network.cancelled, [_first.address, _second.address]);
  });
}
