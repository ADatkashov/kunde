import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:kunde_api/home_service_cases_api.dart';
import 'package:kunde_api/home_service_photos_api.dart';
import 'package:kunde_ui/home_service_cases_panel.dart';

void main() {
  testWidgets(
      'a completed order opens a warranty claim and preserves the key on retry',
      (tester) async {
    final api = _Cases();
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: HomeServiceCasesPanel(
          api: api,
          path: 'home-services/bookings/example/cases',
          customer: true,
          warrantyAvailable: true,
        ),
      ),
    ));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Order cases'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('New case'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Complaint'));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Warranty claim').last);
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextFormField), 'The issue returned');
    await tester.tap(find.widgetWithText(FilledButton, 'Send'));
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(FilledButton, 'Send'));
    await tester.pumpAndSettle();
    expect(api.keys, ['stable-key', 'stable-key']);
    expect(api.payloads.last, {
      'kind': 'WARRANTY',
      'reason': 'DEFECT_RETURNED',
      'description': 'The issue returned',
    });
    expect(find.text('Warranty claim'), findsOneWidget);
  });

  testWidgets(
      'the admin decides with the version of the case it loaded; history shows roles, not users',
      (tester) async {
    final api = _Cases(decisionFlow: true);
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: HomeServiceCasesPanel(
          api: api,
          path: 'admin/home-services/orders/example/cases',
          admin: true,
        ),
      ),
    ));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Order cases'));
    await tester.pumpAndSettle();
    await tester.tap(find.byKey(const ValueKey('case-case-1')));
    await tester.pumpAndSettle();
    expect(find.text('Extra cost without agreement'), findsOneWidget);
    await tester.tap(find.text('History'));
    await tester.pumpAndSettle();
    expect(find.textContaining('Customer · '), findsOneWidget);
    for (final decision in const [
      'UPHELD',
      'DISMISSED',
      'PARTIAL',
      'NO_ACTION'
    ]) {
      expect(find.byKey(ValueKey('case-decision-$decision')), findsOneWidget);
    }
    await tester.tap(find.byKey(const ValueKey('case-decision-PARTIAL')));
    await tester.pumpAndSettle();
    await tester.enterText(find.byType(TextField), 'Agreed partially');
    await tester.pumpAndSettle();
    await tester
        .ensureVisible(find.widgetWithText(FilledButton, 'Save decision'));
    await tester.pumpAndSettle();
    await tester.tap(find.widgetWithText(FilledButton, 'Save decision'));
    await tester.pumpAndSettle();
    expect(api.decisions, [
      ['PARTIAL', 'Agreed partially', 3],
    ]);
  });
}

class _Cases implements HomeServiceCasesApi {
  _Cases({this.decisionFlow = false});

  final bool decisionFlow;
  final decisions = <List<Object>>[];
  final keys = <String>[];
  final payloads = <Map<String, dynamic>>[];

  @override
  Future<bool> available() async => true;

  @override
  String newKey() => 'stable-key';

  @override
  Future<void> create(
      String path, Map<String, dynamic> fields, String key) async {
    keys.add(key);
    payloads.add(fields);
    if (keys.length == 1) throw StateError('Synthetic transient failure');
  }

  @override
  Future<Map<String, dynamic>> detail(String path) async => {
        'item': {
          'id': 'case-1',
          'kind': 'COMPLAINT',
          'reason': 'UNAGREED_EXTRA_COST',
          'description': 'Charged extra',
          'status': 'OPEN',
          'version': 3,
        },
        'messages': <dynamic>[],
        'history': [
          {
            'eventType': 'CREATED',
            'actorRole': 'CUSTOMER',
            'occurredAt': '2026-11-28T10:00:00Z',
          },
        ],
      };

  @override
  HomeServicePhotosApi get photos => _Photos();

  @override
  Future<void> decide(
      String path, String decision, String note, int expectedVersion) async {
    decisions.add([decision, note, expectedVersion]);
  }

  @override
  Future<List<Map<String, dynamic>>> list(String path) async => decisionFlow
      ? [
          {
            'item': {
              'id': 'case-1',
              'kind': 'COMPLAINT',
              'reason': 'UNAGREED_EXTRA_COST',
              'status': 'OPEN',
            },
            'unread': false,
          },
        ]
      : [
          if (keys.length == 2)
            {
              'item': {'id': 'case-1', 'kind': 'WARRANTY', 'status': 'OPEN'},
              'unread': false,
            },
        ];

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}

class _Photos implements HomeServicePhotosApi {
  @override
  Future<bool> available() async => false;

  @override
  Future<List<HomeServicePhoto>> list(String path) async => [];

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}
