import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:kunde_ui/home_service_dispute_panel.dart';

class _Backend {
  _Backend({this.disputes = const [], this.failOpen = false});

  List<Map<String, dynamic>> disputes;
  final bool failOpen;
  final calls = <String>[];
  Map<String, String>? lastHeaders;
  Map<String, dynamic>? lastBody;

  Map<String, dynamic> detail(Map<String, dynamic> d) => {
        'dispute': d,
        'messages': <Map<String, dynamic>>[
          {'id': 1, 'authorRole': 'CUSTOMER', 'body': 'Течёт кран'},
        ],
        'history': <Map<String, dynamic>>[],
      };

  Future<dynamic> call(
    String method,
    String path, {
    Map<String, dynamic>? body,
    Map<String, String>? headers,
    Set<int> expected = const {200},
  }) async {
    calls.add('$method $path');
    if (method == 'POST') {
      lastHeaders = headers;
      lastBody = body;
    }
    if (method == 'GET' && path == 'x/disputes') return disputes;
    if (method == 'GET') return detail(disputes.first);
    if (method == 'POST' && path == 'x/disputes') {
      if (failOpen) throw StateError('409');
      return detail({
        'id': 'd9',
        'kind': body!['kind'],
        'status': 'OPEN',
        'description': body['description'],
        'version': 0,
      });
    }
    if (path.endsWith('/resolution')) {
      disputes = [
        {
          ...disputes.first,
          'status': 'RESOLVED',
          'resolution': body!['resolution'],
          'resolutionNote': body['note'],
        },
      ];
      return detail(disputes.first);
    }
    return detail(disputes.first);
  }
}

Map<String, dynamic> _open() => {
      'id': 'd1',
      'kind': 'WARRANTY',
      'status': 'OPEN',
      'description': 'Течёт кран',
      'version': 0,
    };

Widget _app(_Backend b, {bool canOpen = true, bool canResolve = false}) =>
    MaterialApp(
      home: Scaffold(
        body: SingleChildScrollView(
          child: HomeServiceDisputePanel(
            request: b.call,
            path: 'x/disputes',
            canOpen: canOpen,
            canResolve: canResolve,
          ),
        ),
      ),
    );

void main() {
  testWidgets('a role that cannot open sees nothing without disputes',
      (tester) async {
    await tester.pumpWidget(_app(_Backend(), canOpen: false));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('dispute-panel')), findsNothing);
  });

  testWidgets('the customer opens a dispute once with a stable key',
      (tester) async {
    final backend = _Backend();
    await tester.pumpWidget(_app(backend));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('dispute-open')));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('dispute-submit')), findsOneWidget);
    expect(
        tester
            .widget<FilledButton>(find.byKey(const ValueKey('dispute-submit')))
            .onPressed,
        isNull);
    await tester.tap(find.byKey(const ValueKey('dispute-kind-WARRANTY')));
    await tester.enterText(
        find.byKey(const ValueKey('dispute-description')), 'Течёт кран');
    await tester.pump();
    await tester.tap(find.byKey(const ValueKey('dispute-submit')));
    await tester.pumpAndSettle();
    expect(backend.lastBody, {'kind': 'WARRANTY', 'description': 'Течёт кран'});
    expect(backend.lastHeaders!['Idempotency-Key'], hasLength(36));
  });

  testWidgets('a refused claim keeps the sheet open with a message',
      (tester) async {
    await tester.pumpWidget(_app(_Backend(failOpen: true)));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('dispute-open')));
    await tester.pumpAndSettle();
    await tester.enterText(
        find.byKey(const ValueKey('dispute-description')), 'x');
    await tester.pump();
    await tester.tap(find.byKey(const ValueKey('dispute-submit')));
    await tester.pumpAndSettle();
    expect(find.textContaining('Could not send'), findsOneWidget);
    expect(find.byKey(const ValueKey('dispute-submit')), findsOneWidget);
  });

  testWidgets('a participant reads and replies; only staff sees decisions',
      (tester) async {
    final backend = _Backend(disputes: [_open()]);
    await tester.pumpWidget(_app(backend, canOpen: false));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('dispute-d1')));
    await tester.pumpAndSettle();
    expect(find.text('CUSTOMER: Течёт кран'), findsOneWidget);
    expect(find.byKey(const ValueKey('dispute-resolve-PARTIAL')), findsNothing);
    await tester.enterText(
        find.byKey(const ValueKey('dispute-reply')), 'Приедем завтра');
    await tester.tap(find.byKey(const ValueKey('dispute-send')));
    await tester.pumpAndSettle();
    expect(backend.calls, contains('POST x/disputes/d1/messages'));
    expect(backend.lastBody, {'body': 'Приедем завтра'});
  });

  testWidgets('staff records a decision with the version it saw',
      (tester) async {
    final backend = _Backend(disputes: [_open()]);
    await tester.pumpWidget(_app(backend, canOpen: false, canResolve: true));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('dispute-d1')));
    await tester.pumpAndSettle();
    await tester.enterText(
        find.byKey(const ValueKey('dispute-reply')), 'Фото подтверждают');
    await tester
        .tap(find.byKey(const ValueKey('dispute-resolve-CUSTOMER_FAVOR')));
    await tester.pumpAndSettle();
    expect(backend.lastBody!['expectedVersion'], 0);
    expect(backend.calls, contains('POST x/disputes/d1/resolution'));
    expect(find.text('In favour of customer'), findsOneWidget);
  });
}
