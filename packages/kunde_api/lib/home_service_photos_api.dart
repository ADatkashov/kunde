import 'package:kunde_auth/auth_repository.dart';

import 'partner_api.dart';

final class HomeServicePhoto {
  const HomeServicePhoto(this.id, this.purpose, this.moderation);

  factory HomeServicePhoto.fromJson(Map<String, dynamic> json) =>
      HomeServicePhoto(
        json['id'] as String,
        json['purpose'] as String,
        json['moderation'] as String,
      );

  final String id;
  final String purpose;
  final String moderation;
}

class HomeServicePhotosApi {
  const HomeServicePhotosApi(AuthRepository auth)
    : _auth = auth,
      _partner = null;
  const HomeServicePhotosApi.partner(PartnerApi partner)
    : _partner = partner,
      _auth = null;

  final AuthRepository? _auth;
  final PartnerApi? _partner;

  Future<dynamic> _get(String path) => _partner != null
      ? _partner.getJson(path)
      : _auth!.authorizedJson('GET', path);

  Future<bool> available() async {
    try {
      final capability = await _get('home-services/photos/availability');
      return capability is Map && capability['enabled'] == true;
    } on IdentityApiError catch (error) {
      if (error.status == 404) return false;
      rethrow;
    } on PartnerApiException catch (error) {
      if (error.statusCode == 404) return false;
      rethrow;
    }
  }

  Future<List<HomeServicePhoto>> list(String path) async {
    final data = await _get(path) as List<dynamic>;
    return data
        .map((item) => HomeServicePhoto.fromJson(item as Map<String, dynamic>))
        .toList();
  }

  Future<Uri> signedRead(String path, String id) async {
    final result = (await _get('$path/$id')) as Map<String, dynamic>;
    return Uri.parse(result['url'] as String);
  }

  Future<void> upload(
    String path, {
    required List<int> bytes,
    required String contentType,
    required String idempotencyKey,
    required void Function(double) onProgress,
    String? purpose,
  }) async {
    final target = purpose == null
        ? path
        : '$path?purpose=${Uri.encodeQueryComponent(purpose)}';
    if (_partner case final partner?) {
      await partner.uploadImage(
        target,
        bytes: bytes,
        contentType: contentType,
        idempotencyKey: idempotencyKey,
        onProgress: onProgress,
      );
    } else {
      await _auth!.authorizedImage(
        target,
        bytes: bytes,
        contentType: contentType,
        idempotencyKey: idempotencyKey,
        onProgress: onProgress,
      );
    }
  }

  Future<void> delete(String path, String id) async {
    if (_partner case final partner?) {
      await partner.deleteJson('$path/$id');
    } else {
      await _auth!.authorizedJson('DELETE', '$path/$id', expected: const {204});
    }
  }

  Future<void> moderate(String path, String id, String decision) async {
    await _auth!.authorizedJson(
      'PUT',
      '$path/$id/moderation?decision=${Uri.encodeQueryComponent(decision)}',
      expected: const {204},
    );
  }
}
