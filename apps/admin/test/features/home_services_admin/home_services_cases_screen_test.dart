import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:kunde_admin/features/home_services_admin/home_services_cases_screen.dart';
import 'package:kunde_auth/auth_repository.dart';

class _Session implements AuthRepository {
  _Session({this.fail = false, this.empty = false});

  final bool fail;
  final bool empty;
  final calls = <String>[];

  Map<String, dynamic> _case(String status) => {
        'id': 'c1',
        'orderId': 'b1',
        'kind': 'WARRANTY',
        'reason': 'DEFECT_RETURNED',
        'description': 'Течёт кран',
        'status': status,
        'version': 0,
        'createdAt': '2026-11-28T10:00:00Z',
      };

  @override
  Future<dynamic> authorizedJson(
    String method,
    String path, {
    Map<String, dynamic>? body,
    Set<int> expected = const {200},
    Map<String, String>? headers,
  }) async {
    calls.add('$method $path');
    if (fail) throw Exception('offline');
    if (path.startsWith('admin/home-services/cases')) {
      return empty ? <dynamic>[] : [_case('OPEN')];
    }
    if (path == 'home-services/cases/availability') return {'enabled': true};
    if (path.endsWith('/photos')) return <dynamic>[];
    if (path.endsWith('/cases')) {
      return [
        {'item': _case('OPEN'), 'unread': false},
      ];
    }
    return {
      'item': _case('OPEN'),
      'messages': <dynamic>[],
      'history': <dynamic>[],
    };
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

Widget _app(AuthRepository auth) =>
    MaterialApp(home: HomeServicesCasesScreen(auth: auth));

void main() {
  testWidgets('the queue starts with open cases and searches by text',
      (tester) async {
    final auth = _Session();
    await tester.pumpWidget(_app(auth));
    await tester.pumpAndSettle();
    expect(
        auth.calls.first, 'GET admin/home-services/cases?limit=50&status=OPEN');
    expect(find.text('Течёт кран'), findsOneWidget);

    await tester.enterText(
        find.byKey(const ValueKey('cases-search')), 'кран 100%');
    await tester.testTextInput.receiveAction(TextInputAction.search);
    await tester.pumpAndSettle();
    expect(auth.calls.last, contains('q=%D0%BA%D1%80%D0%B0%D0%BD+100%25'));
  });

  testWidgets('status and kind filters reload the queue', (tester) async {
    final auth = _Session();
    await tester.pumpWidget(_app(auth));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('status-ALL')));
    await tester.pumpAndSettle();
    expect(auth.calls.last, 'GET admin/home-services/cases?limit=50');
    await tester.ensureVisible(find.byKey(const ValueKey('kind-WARRANTY')));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('kind-WARRANTY')));
    await tester.pumpAndSettle();
    expect(auth.calls.last,
        'GET admin/home-services/cases?limit=50&kind=WARRANTY');
  });

  testWidgets('a row opens the order case with the four decisions',
      (tester) async {
    final auth = _Session();
    await tester.pumpWidget(_app(auth));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('case-row-c1')));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Order cases'));
    await tester.pumpAndSettle();
    expect(auth.calls, contains('GET admin/home-services/orders/b1/cases'));
    await tester.tap(find.byKey(const ValueKey('case-c1')));
    await tester.pumpAndSettle();
    for (final decision in const [
      'UPHELD',
      'DISMISSED',
      'PARTIAL',
      'NO_ACTION'
    ]) {
      expect(find.byKey(ValueKey('case-decision-$decision')), findsOneWidget);
    }
  });

  testWidgets('empty and failed queues are explained, failure can retry',
      (tester) async {
    await tester.pumpWidget(_app(_Session(empty: true)));
    await tester.pumpAndSettle();
    expect(find.text('No cases'), findsOneWidget);

    await tester.pumpWidget(
        KeyedSubtree(key: UniqueKey(), child: _app(_Session(fail: true))));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('cases-retry')), findsOneWidget);
  });
}
