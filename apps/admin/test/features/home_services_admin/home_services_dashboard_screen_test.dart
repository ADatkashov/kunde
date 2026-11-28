import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:kunde_admin/features/home_services_admin/home_services_dashboard_screen.dart';
import 'package:kunde_auth/auth_repository.dart';

class _Session implements AuthRepository {
  _Session({this.fail = false, this.empty = false});

  final bool fail;
  final bool empty;
  final calls = <String>[];

  @override
  Future<dynamic> authorizedJson(
    String method,
    String path, {
    Map<String, dynamic>? body,
    Set<int> expected = const {200},
    Map<String, String>? headers,
  }) async {
    calls.add(path);
    if (fail) throw Exception('offline');
    return {
      'from': '2026-11-01',
      'to': '2026-11-30',
      'kpi': {
        'partners': 4,
        'masters': 12,
        'newOrders': empty ? 0 : 30,
        'activeOrders': 5,
        'completedOrders': 20,
        'cancelledOrders': 3,
        'averageCheckMinor': empty ? null : 1725000,
        'gmvMinor': empty ? 0 : 34500000,
        'averageRating': empty ? null : 4.6,
        'ratingCount': empty ? 0 : 9,
        'openDisputes': 1,
        'disputesInPeriod': 2,
        'averageAssignMinutes': null,
        'averageArrivalMinutes': null,
      },
      'days': empty
          ? []
          : [
              {'date': '2026-11-27', 'created': 4, 'cancelled': 1},
              {'date': '2026-11-28', 'created': 9, 'cancelled': 0},
            ],
      'services': empty
          ? []
          : [
              {'name': 'Генеральная уборка', 'orders': 18},
              {'name': 'Сантехник', 'orders': 6},
            ],
      'recent': empty
          ? []
          : [
              {
                'id': 'o1',
                'bookingNumber': 'KND-100001',
                'serviceName': 'Сантехник',
                'venueName': 'Clean Co',
                'status': 'COMPLETED',
                'priceMinor': 800000,
                'createdAt': '2026-11-28T08:00:00Z',
              },
            ],
      'problems': [
        {
          'bookingId': 'b9',
          'bookingNumber': 'KND-100009',
          'reason': 'OPEN_DISPUTE',
          'since': '2026-11-28T08:00:00Z',
        },
      ],
    };
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

void _tall(WidgetTester tester) {
  tester.view.physicalSize = const Size(900, 3600);
  tester.view.devicePixelRatio = 1;
  addTearDown(tester.view.reset);
}

Widget _app(AuthRepository auth) =>
    MaterialApp(home: HomeServicesDashboardScreen(auth: auth));

void main() {
  testWidgets('shows server numbers; missing values are dashes, not zeros',
      (tester) async {
    _tall(tester);
    final auth = _Session();
    await tester.pumpWidget(_app(auth));
    await tester.pumpAndSettle();
    expect(
        auth.calls.single, startsWith('admin/home-services/dashboard?from='));
    expect(find.byKey(const ValueKey('kpi-Partners')), findsOneWidget);
    expect(find.text('4.6 (9)'), findsOneWidget);
    expect(find.text('—'), findsNWidgets(2)); // assignment and arrival time
    expect(find.byKey(const ValueKey('dashboard-gmv')), findsOneWidget);
    expect(find.byKey(const ValueKey('orders-chart')), findsOneWidget);
    expect(find.text('KND-100009'), findsOneWidget);
  });

  testWidgets('without orders the average check and rating are dashes',
      (tester) async {
    _tall(tester);
    await tester.pumpWidget(_app(_Session(empty: true)));
    await tester.pumpAndSettle();
    expect(find.text('—'), findsNWidgets(4));
    expect(find.text('No data'), findsWidgets);
  });

  testWidgets('another period reloads with new dates', (tester) async {
    final auth = _Session();
    await tester.pumpWidget(_app(auth));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('period-7')));
    await tester.pumpAndSettle();
    expect(auth.calls.length, 2);
    expect(auth.calls.last, isNot(equals(auth.calls.first)));
  });

  testWidgets('a failed load offers a retry', (tester) async {
    await tester.pumpWidget(_app(_Session(fail: true)));
    await tester.pumpAndSettle();
    expect(find.byKey(const ValueKey('dashboard-retry')), findsOneWidget);
  });
}
