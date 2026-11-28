import 'dart:async';
import 'dart:convert';

import 'package:flutter/material.dart';
import 'package:flutter_test/flutter_test.dart';
import 'package:kunde_api/home_service_photos_api.dart';
import 'package:kunde_ui/home_service_photo_panel.dart';

void main() {
  testWidgets('retries a prepared upload with its original key',
      (tester) async {
    final api = _Photos();
    final draft = HomeServicePhotoDraft(
      base64Decode(
          'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jF2sAAAAASUVORK5CYII='),
      'image/png',
      'PROBLEM',
    );
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: HomeServicePhotoPanel(
          api: api,
          path: 'home-services/bookings/order/photos',
          initial: [draft],
          purposes: const {'PROBLEM'},
        ),
      ),
    ));
    await tester.pump();
    final progress = tester.widgetList<LinearProgressIndicator>(
        find.byType(LinearProgressIndicator));
    expect(progress.any((item) => item.value == .5), isTrue);
    api.firstAttempt.completeError(StateError('synthetic upload failure'));
    await tester.pumpAndSettle();
    final retry = find.widgetWithText(FilledButton, 'Retry');
    expect(retry, findsOneWidget);
    await tester.tap(retry);
    await tester.pumpAndSettle();
    expect(api.keys, [draft.idempotencyKey, draft.idempotencyKey]);
    expect(retry, findsNothing);
    expect(find.text('Problem'), findsOneWidget);
  });

  testWidgets('moderator can hide a photo and reload its recorded state',
      (tester) async {
    final api = _Photos()..moderation = 'PENDING';
    await tester.pumpWidget(MaterialApp(
      home: Scaffold(
        body: HomeServicePhotoPanel(
            api: api, path: 'admin/photos', moderator: true),
      ),
    ));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Photos'));
    await tester.pumpAndSettle();
    expect(find.text('In review'), findsOneWidget);
    await tester.tap(find.byType(PopupMenuButton<String>));
    await tester.pumpAndSettle();
    await tester.tap(find.text('Hide'));
    await tester.pumpAndSettle();
    expect(find.text('Hidden'), findsOneWidget);
  });
}

class _Photos implements HomeServicePhotosApi {
  final firstAttempt = Completer<void>();
  final keys = <String>[];
  String? moderation;

  @override
  Future<bool> available() async => true;

  @override
  Future<List<HomeServicePhoto>> list(String path) async => moderation == null
      ? []
      : [HomeServicePhoto('photo', 'PROBLEM', moderation!)];

  @override
  Future<void> upload(
    String path, {
    required List<int> bytes,
    required String contentType,
    required String idempotencyKey,
    required void Function(double) onProgress,
    String? purpose,
  }) async {
    keys.add(idempotencyKey);
    onProgress(.5);
    if (keys.length == 1) await firstAttempt.future;
    moderation = 'PRIVATE';
  }

  @override
  Future<void> moderate(String path, String id, String decision) async {
    moderation = decision;
  }

  @override
  dynamic noSuchMethod(Invocation invocation) => super.noSuchMethod(invocation);
}
