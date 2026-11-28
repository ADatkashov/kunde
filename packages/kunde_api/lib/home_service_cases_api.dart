import 'package:kunde_auth/auth_repository.dart';

import 'booking_api.dart';
import 'home_service_photos_api.dart';
import 'partner_api.dart';

class HomeServiceCasesApi {
  const HomeServiceCasesApi(AuthRepository auth)
      : _auth = auth,
        _partner = null;
  const HomeServiceCasesApi.partner(PartnerApi partner)
      : _partner = partner,
        _auth = null;

  final AuthRepository? _auth;
  final PartnerApi? _partner;

  HomeServicePhotosApi get photos => _partner != null
      ? HomeServicePhotosApi.partner(_partner)
      : HomeServicePhotosApi(_auth!);

  Future<Object?> _get(String path) =>
      _partner?.getJson(path) ?? _auth!.authorizedJson('GET', path);

  Future<bool> available() async {
    final value = await _get('home-services/cases/availability');
    return value is Map && value['enabled'] == true;
  }

  Future<List<Map<String, dynamic>>> list(String path) async =>
      (await _get(path) as List).cast<Map<String, dynamic>>();

  Future<Map<String, dynamic>> detail(String path) async =>
      (await _get(path) as Map).cast<String, dynamic>();

  String newKey() => BookingApi.newIdempotencyKey();

  Future<void> create(
    String path,
    Map<String, dynamic> fields,
    String key,
  ) async {
    await _auth!.authorizedJson(
      'POST',
      path,
      body: fields,
      expected: const {200, 201},
      headers: {'Idempotency-Key': key},
    );
  }

  Future<void> reply(String path, String message, String key) async {
    final body = {'message': message};
    if (_partner case final partner?) {
      await partner.postMap('$path/replies', body, idempotencyKey: key);
    } else {
      await _auth!.authorizedJson('POST', '$path/replies',
          body: body, headers: {'Idempotency-Key': key});
    }
  }

  Future<void> decide(
    String path,
    String decision,
    String note,
    int expectedVersion,
  ) async {
    await _auth!.authorizedJson(
      'PUT',
      '$path/decision',
      body: {
        'decision': decision,
        'note': note,
        'expectedVersion': expectedVersion,
      },
    );
  }
}
