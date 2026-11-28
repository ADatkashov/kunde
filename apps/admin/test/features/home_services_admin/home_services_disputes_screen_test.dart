import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:kunde_admin/features/home_services_admin/home_services_disputes_screen.dart';
import 'package:kunde_auth/auth_repository.dart';

class _Session implements AuthRepository {
  _Session({this.fail = false, this.empty = false});

  final bool fail;
  final bool empty;
  final calls = <String>[];

  Map<String, dynamic> _dispute(String status) => {
        'id': 'd1',
        'bookingId': 'b1',
        'kind': 'WARRANTY',
        'description': 'Течёт кран',
        'status': status,
        'version': 0,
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
    if (path.startsWith('admin/home-services/disputes')) {
      return empty ? <dynamic>[] : [_dispute('OPEN')];
    }
    if (path.endsWith('/photos')) return <dynamic>[];
    if (path.endsWith('/disputes')) return [_dispute('OPEN')];
    return {
      'dispute': _dispute('OPEN'),
      'messages': <dynamic>[],
      'history': <dynamic>[],
    };
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

Widget _app(AuthRepository auth) =>
    MaterialApp(home: HomeServicesDisputesScreen(auth: auth));

void main() {
  testWidgets('the queue starts with open disputes and searches by text',
      (tester) async {
    final auth = _Session();
    await tester.pumpWidget(_app(auth));
    await tester.pumpAndSettle();
    expect(auth.calls.first,
        'GET admin/home-services/disputes?limit=50&status=OPEN');
    expect(find.text('Течёт кран'), findsOneWidget);

    await tester.enterText(
        find.byKey(const ValueKey('disputes-search')), 'кран 100%');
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
    expect(auth.calls.last, 'GET admin/home-services/disputes?limit=50');
    await tester.ensureVisible(find.byKey(const ValueKey('kind-WARRANTY')));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('kind-WARRANTY')));
    await tester.pumpAndSettle();
    expect(auth.calls.last,
        'GET admin/home-services/disputes?limit=50&kind=WARRANTY');
  });

  testWidgets('a row opens the order case with decision buttons',
      (tester) async {
    final auth = _Session();
    await tester.pumpWidget(_app(auth));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('dispute-row-d1')));
    await tester.pumpAndSettle();
    expect(auth.calls, contains('GET admin/home-services/orders/b1/disputes'));
    await tester.tap(find.byKey(const ValueKey('dispute-d1')));
    await tester.pumpAndSettle();
    expect(
        find.byKey(const ValueKey('dispute-resolve-PARTIAL')), findsOneWidget);
  });

  testWidgets('empty and failed queues are explained, failure can retry',
      (tester) async {
    await tester.pumpWidget(_app(_Session(empty: true)));
    await tester.pumpAndSettle();
    expect(find.text('No disputes'), findsOneWidget);

    await tester.pumpWidget(
        KeyedSubtree(key: UniqueKey(), child: _app(_Session(fail: true))));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('disputes-retry')), findsOneWidget);
  });
}
