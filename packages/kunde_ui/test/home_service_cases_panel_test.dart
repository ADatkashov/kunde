import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:kunde_api/home_service_cases_api.dart';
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
}

class _Cases implements HomeServiceCasesApi {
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
  Future<List<Map<String, dynamic>>> list(String path) async => [
        if (keys.length == 2)
          {
            'item': {'id': 'case-1', 'kind': 'WARRANTY', 'status': 'OPEN'},
            'unread': false,
          },
      ];

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}
