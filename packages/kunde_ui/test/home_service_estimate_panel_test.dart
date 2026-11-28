import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:kunde_ui/home_service_estimate_panel.dart';

class _Backend {
  _Backend({this.empty = false, this.fail = false});

  bool pending = true;
  final bool empty;
  final bool fail;
  final posts = <String>[];
  Map<String, dynamic>? lastBody;
  Map<String, String>? lastHeaders;

  Map<String, dynamic> overview() => {
        'summary': {
          'basePriceMinor': 1500000,
          'acceptedExtraMinor': 0,
          'finalPriceMinor': 1500000,
          'pendingExtraMinor': pending ? 1200000 : 0,
        },
        'estimates': empty
            ? <dynamic>[]
            : [
                {
                  'id': 'e1',
                  'sequence': 1,
                  'kind': 'EXTRA_WORK',
                  'reason': 'Протечка',
                  'status': pending ? 'PENDING' : 'ACCEPTED',
                  'totalMinor': 1200000,
                  'version': 0,
                  'items': [
                    {
                      'position': 1,
                      'title': 'Сифон',
                      'quantity': 2,
                      'unitPriceMinor': 600000,
                      'lineTotalMinor': 1200000,
                    },
                  ],
                },
              ],
      };

  Future<dynamic> call(
    String method,
    String path, {
    Map<String, dynamic>? body,
    Map<String, String>? headers,
    Set<int> expected = const {200},
  }) async {
    if (fail) throw StateError('offline');
    if (method == 'POST') {
      posts.add(path);
      lastBody = body;
      lastHeaders = headers;
      pending = false;
    }
    return overview();
  }
}

Widget _app(_Backend b, EstimateRole role, {bool canPropose = false}) =>
    MaterialApp(
      home: Scaffold(
        body: SingleChildScrollView(
          child: HomeServiceEstimatePanel(
            request: b.call,
            path: 'x/estimates',
            role: role,
            canPropose: canPropose,
          ),
        ),
      ),
    );

void main() {
  testWidgets('a reader without proposals sees nothing', (tester) async {
    await tester.pumpWidget(_app(_Backend(empty: true), EstimateRole.reader));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('estimate-panel')), findsNothing);
  });

  testWidgets('the customer sees server totals and approves with the version',
      (tester) async {
    final b = _Backend();
    await tester.pumpWidget(_app(b, EstimateRole.customer));
    await tester.pumpAndSettle();
    expect(find.text('Sifon'), findsNothing);
    expect(find.textContaining('Сифон × 2'), findsOneWidget);
    expect(find.byKey(const ValueKey('estimate-final')), findsOneWidget);
    await tester.tap(find.byKey(const ValueKey('estimate-accept-e1')));
    await tester.pumpAndSettle();
    expect(b.posts, ['x/estimates/e1/decision']);
    expect(b.lastBody, {'action': 'ACCEPT', 'expectedVersion': 0});
    expect(find.byKey(const ValueKey('estimate-accept-e1')), findsNothing);
  });

  testWidgets('the customer can decline', (tester) async {
    final b = _Backend();
    await tester.pumpWidget(_app(b, EstimateRole.customer));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('estimate-reject-e1')));
    await tester.pumpAndSettle();
    expect(b.lastBody!['action'], 'REJECT');
  });

  testWidgets('the master cannot decide but can withdraw', (tester) async {
    final b = _Backend();
    await tester.pumpWidget(_app(b, EstimateRole.executor));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('estimate-accept-e1')), findsNothing);
    await tester.tap(find.byKey(const ValueKey('estimate-withdraw-e1')));
    await tester.pumpAndSettle();
    expect(b.posts, ['x/estimates/e1/withdraw']);
  });

  testWidgets('the master proposes with whole tenge sent as minor units',
      (tester) async {
    final b = _Backend(empty: true);
    await tester.pumpWidget(_app(b, EstimateRole.executor, canPropose: true));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('estimate-propose')));
    await tester.pumpAndSettle();
    expect(
        tester
            .widget<FilledButton>(find.byKey(const ValueKey('estimate-submit')))
            .onPressed,
        isNull);
    await tester.enterText(
        find.byKey(const ValueKey('estimate-reason')), 'Течёт');
    await tester.enterText(
        find.byKey(const ValueKey('estimate-title-0')), 'Сифон');
    await tester.enterText(find.byKey(const ValueKey('estimate-qty-0')), '2');
    await tester.enterText(
        find.byKey(const ValueKey('estimate-price-0')), '3500');
    await tester.pump();
    await tester.tap(find.byKey(const ValueKey('estimate-submit')));
    await tester.pumpAndSettle();
    expect(b.lastBody, {
      'kind': 'EXTRA_WORK',
      'reason': 'Течёт',
      'items': [
        {'title': 'Сифон', 'quantity': 2, 'unitPriceMinor': 350000},
      ],
    });
    expect(b.lastHeaders!['Idempotency-Key'], hasLength(36));
  });

  testWidgets('a failed load can be retried', (tester) async {
    await tester.pumpWidget(_app(_Backend(fail: true), EstimateRole.customer));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('estimate-retry')), findsOneWidget);
  });
}
