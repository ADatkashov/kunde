import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:kunde_ui/home_service_notifications.dart';

class _Backend {
  _Backend({this.fail = false, this.empty = false});

  final bool fail;
  final bool empty;
  final calls = <String>[];
  bool readAll = false;
  final readIds = <String>{};

  Future<dynamic> call(
    String method,
    String path, {
    Map<String, dynamic>? body,
    Map<String, String>? headers,
    Set<int> expected = const {200},
  }) async {
    calls.add('$method $path');
    if (fail) throw StateError('offline');
    if (method == 'POST') {
      if (path.endsWith('/read-all')) readAll = true;
      if (path.endsWith('/n1/read')) readIds.add('n1');
      return null;
    }
    bool isRead(String id) => readAll || readIds.contains(id);
    return {
      'unread': empty ? 0 : (isRead('n1') ? 0 : 2),
      'items': empty
          ? <dynamic>[]
          : [
              {
                'id': 'n1',
                'kind': 'ESTIMATE_PROPOSED',
                'bookingId': 'b1',
                'createdAt': '2026-11-28T10:00:00Z',
                'read': isRead('n1'),
              },
              {
                'id': 'n2',
                'kind': 'VISIT_ARRIVED',
                'bookingId': 'b1',
                'createdAt': '2026-11-28T09:00:00Z',
                'read': readAll,
              },
            ],
    };
  }
}

Widget _app(Widget home) =>
    MaterialApp(home: Scaffold(appBar: AppBar(actions: [home])));

void main() {
  testWidgets('the bell shows the unread count and opens the list',
      (tester) async {
    final b = _Backend();
    await tester.pumpWidget(_app(HomeServiceNotificationsButton(
        request: b.call, path: 'x/notifications')));
    await tester.pumpAndSettle();
    expect(find.text('2'), findsOneWidget);
    await tester.tap(find.byKey(const ValueKey('notifications-bell')));
    await tester.pumpAndSettle();
    expect(find.text('The master proposed an estimate'), findsOneWidget);
    expect(find.text('The master has arrived'), findsOneWidget);
  });

  testWidgets('tapping marks one read and opens the order', (tester) async {
    final b = _Backend();
    String? opened;
    await tester.pumpWidget(MaterialApp(
      home: HomeServiceNotificationsScreen(
        request: b.call,
        path: 'x/notifications',
        onOpenOrder: (id) => opened = id,
      ),
    ));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('notification-n1')));
    await tester.pumpAndSettle();
    expect(b.calls, contains('POST x/notifications/n1/read'));
    expect(opened, 'b1');
  });

  testWidgets('mark all read reloads the list', (tester) async {
    final b = _Backend();
    await tester.pumpWidget(MaterialApp(
        home: HomeServiceNotificationsScreen(
            request: b.call, path: 'x/notifications')));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('notifications-read-all')));
    await tester.pumpAndSettle();
    expect(b.readAll, isTrue);
    expect(
        tester
            .widget<TextButton>(
                find.byKey(const ValueKey('notifications-read-all')))
            .onPressed,
        isNull);
  });

  testWidgets('empty and failed states are explained', (tester) async {
    await tester.pumpWidget(MaterialApp(
        home: HomeServiceNotificationsScreen(
            request: _Backend(empty: true).call, path: 'x')));
    await tester.pumpAndSettle();
    expect(find.text('No notifications'), findsOneWidget);
    await tester.pumpWidget(MaterialApp(
        key: UniqueKey(),
        home: HomeServiceNotificationsScreen(
            request: _Backend(fail: true).call, path: 'x')));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('notifications-retry')), findsOneWidget);
  });

  testWidgets('a quiet bell when loading fails', (tester) async {
    await tester.pumpWidget(_app(HomeServiceNotificationsButton(
        request: _Backend(fail: true).call, path: 'x')));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('notifications-bell')), findsOneWidget);
    expect(find.text('2'), findsNothing);
  });
}
