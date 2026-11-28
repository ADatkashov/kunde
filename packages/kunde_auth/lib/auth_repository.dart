import 'dart:async';
import 'dart:convert';

import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter_appauth/flutter_appauth.dart';
import 'package:flutter_secure_storage/flutter_secure_storage.dart';
import 'package:http/http.dart' as http;
import 'package:kunde_session/kunde_session.dart';

import 'image_upload_request.dart';

class SessionExpired implements Exception {}

class IdentityUnavailable implements Exception {}

class AuthTokens {
  const AuthTokens(this.access, this.refresh, this.id, this.expires);
  final String access;
  final String refresh;
  final String? id;
  final DateTime expires;
}

abstract interface class TokenVault {
  Future<String?> read();
  Future<void> write(String value);
  Future<void> clear();
}

class SecureTokenVault implements TokenVault {
  /// [key] isolates the session of an app role. The default is the Consumer key.
  const SecureTokenVault({this.key = defaultKey, this.legacyKey});

  /// Session store of an operator app with its own key space (`kunde.<role>.session.v1`). Builds that predate the
  /// split kept the session under the Consumer key, so the first read moves it to the role key (copy, then delete the
  /// old entry: a failed write never loses the session).
  const SecureTokenVault.role(String role)
      : key = 'kunde.$role.session.v1',
        legacyKey = defaultKey;

  static const defaultKey = 'kunde.consumer.session.v1';
  static const _storage = FlutterSecureStorage(
      iOptions: IOSOptions(
          accessibility: KeychainAccessibility.unlocked_this_device));
  final String key;

  /// Previous location of the same session, migrated on first read; null when there is nothing to migrate.
  final String? legacyKey;

  @override
  Future<String?> read() async {
    final current = await _storage.read(key: key);
    final legacy = legacyKey;
    if (current != null || legacy == null || legacy == key) return current;
    final old = await _storage.read(key: legacy);
    if (old == null) return null;
    await _storage.write(key: key, value: old);
    await _storage.delete(key: legacy);
    return old;
  }

  @override
  Future<void> write(String value) => _storage.write(key: key, value: value);
  @override
  Future<void> clear() async {
    await _storage.delete(key: key);
    final legacy = legacyKey;
    if (legacy != null && legacy != key) await _storage.delete(key: legacy);
  }
}

/// Gateways that end the server-side session with the refresh token (phone OTP).
abstract interface class SessionRevoker {
  Future<void> revoke(String refreshToken);
}

abstract interface class OAuthGateway {
  Future<AuthTokens> login({bool register = false});
  Future<AuthTokens> refresh(String refreshToken);
  Future<void> logout(String? idToken);
}

class AppAuthGateway implements OAuthGateway {
  AppAuthGateway({
    required String issuer,
    required this.clientId,
    this.redirect = 'com.kunde.mobile:/oauth2redirect',
  }) : issuer = issuer.endsWith('/')
            ? issuer.substring(0, issuer.length - 1)
            : issuer;
  final String issuer;
  final String clientId;
  final String redirect;
  static const _auth = FlutterAppAuth();
  static const _scopes = ['openid', 'profile', 'kunde.consumer'];

  bool get _allowHttp {
    final uri = Uri.parse(issuer);
    return kDebugMode &&
        uri.scheme == 'http' &&
        ['localhost', '127.0.0.1', '::1'].contains(uri.host);
  }

  void _validate() {
    final uri = Uri.parse(issuer);
    if (clientId.isEmpty ||
        uri.host.isEmpty ||
        uri.userInfo.isNotEmpty ||
        uri.hasFragment ||
        uri.hasQuery ||
        (uri.scheme != 'https' && !_allowHttp)) {
      throw IdentityUnavailable();
    }
  }

  AuthTokens _tokens(TokenResponse response) {
    final access = response.accessToken;
    final refresh = response.refreshToken;
    final expires = response.accessTokenExpirationDateTime;
    if (access == null ||
        access.isEmpty ||
        refresh == null ||
        refresh.isEmpty ||
        expires == null ||
        !expires.isAfter(DateTime.now())) {
      throw SessionExpired();
    }
    return AuthTokens(access, refresh, response.idToken, expires);
  }

  @override
  Future<AuthTokens> login({bool register = false}) async {
    _validate();
    return _tokens(
      await _auth.authorizeAndExchangeCode(
        AuthorizationTokenRequest(
          clientId,
          redirect,
          issuer: register ? null : issuer,
          serviceConfiguration: register
              ? AuthorizationServiceConfiguration(
                  authorizationEndpoint:
                      '$issuer/protocol/openid-connect/registrations',
                  tokenEndpoint: '$issuer/protocol/openid-connect/token',
                  endSessionEndpoint: '$issuer/protocol/openid-connect/logout',
                )
              : null,
          scopes: _scopes,
          allowInsecureConnections: _allowHttp,
        ),
      ),
    );
  }

  @override
  Future<AuthTokens> refresh(String refreshToken) async {
    _validate();
    try {
      return _tokens(
        await _auth.token(
          TokenRequest(
            clientId,
            redirect,
            issuer: issuer,
            refreshToken: refreshToken,
            scopes: _scopes,
            allowInsecureConnections: _allowHttp,
          ),
        ),
      );
    } on FlutterAppAuthPlatformException catch (error) {
      final code = error.platformErrorDetails.error;
      if (code == 'invalid_grant' || code == 'invalid_token') {
        throw SessionExpired();
      }
      if (code == null ||
          code == 'server_error' ||
          code == 'temporarily_unavailable' ||
          code == 'network_error') {
        throw IdentityUnavailable();
      }
      throw SessionExpired();
    } on PlatformException {
      // Native transport errors without OAuth details do not confirm revocation.
      throw IdentityUnavailable();
    }
  }

  @override
  Future<void> logout(String? idToken) async {
    _validate();
    if (idToken == null) throw IdentityUnavailable();
    await _auth.endSession(
      EndSessionRequest(
        issuer: issuer,
        idTokenHint: idToken,
        postLogoutRedirectUrl: redirect,
        allowInsecureConnections: _allowHttp,
      ),
    );
  }
}

/// The Consumer/operator adapter of the shared token-session core: it keeps the stored format
/// (`issuerVersion`, `context`, `refresh`, `id`) of the installed apps and fails closed on anything foreign.
class _VaultPersistence implements SessionPersistence {
  _VaultPersistence(this.vault, this.context);
  final TokenVault vault;
  final String context;

  @override
  Future<StoredSession?> load() async {
    final saved = await vault.read();
    if (saved == null) return null;
    try {
      final value = jsonDecode(saved) as Map<String, dynamic>;
      final refresh = value['refresh'];
      if (value['issuerVersion'] != 2 ||
          value['context'] != context ||
          refresh is! String ||
          refresh.isEmpty) {
        throw const SessionRejected();
      }
      final id = value['id'];
      return StoredSession(refresh, {if (id is String) 'id': id});
    } on SessionRejected {
      rethrow;
    } catch (_) {
      throw const SessionRejected();
    }
  }

  @override
  Future<void> save(StoredSession session) => vault.write(
        jsonEncode({
          'issuerVersion': 2,
          'context': context,
          'refresh': session.refresh,
          'id': session.extras['id'],
        }),
      );

  @override
  Future<void> clear() => vault.clear();
}

class _GatewayRefresher implements TokenRefresher {
  _GatewayRefresher(this.gateway);
  final OAuthGateway gateway;

  @override
  Future<IssuedTokens> refresh(String refreshToken) async {
    try {
      return AuthRepository._issued(await gateway.refresh(refreshToken));
    } on IdentityUnavailable {
      throw const SessionUnavailable();
    } catch (_) {
      throw const SessionRejected();
    }
  }
}

class AuthRepository extends ChangeNotifier {
  AuthRepository({
    required this.gateway,
    required this.vault,
    required this.apiBase,
    http.Client? client,
  }) : _client = client ?? http.Client() {
    final local = kDebugMode &&
        apiBase.scheme == 'http' &&
        ['localhost', '127.0.0.1', '10.0.2.2', '::1'].contains(apiBase.host);
    if ((apiBase.scheme != 'https' && !local) ||
        apiBase.userInfo.isNotEmpty ||
        apiBase.hasFragment ||
        apiBase.hasQuery ||
        !apiBase.path.endsWith('/')) {
      throw IdentityUnavailable();
    }
    _session = TokenSession(
      persistence: _VaultPersistence(vault, _context),
      refresher: _GatewayRefresher(gateway),
    )..addListener(notifyListeners);
  }
  final OAuthGateway gateway;
  final TokenVault vault;
  final Uri apiBase;
  final http.Client _client;
  late final TokenSession _session;
  bool get expired => _session.expired;
  bool get authenticated => _session.authenticated;
  bool get usesPhoneOtp => gateway is SessionRevoker;
  String get _context => gateway is AppAuthGateway
      ? '${(gateway as AppAuthGateway).issuer}|${(gateway as AppAuthGateway).clientId}|$apiBase'
      : apiBase.toString();

  static IssuedTokens _issued(AuthTokens tokens) => IssuedTokens(
        access: tokens.access,
        refresh: tokens.refresh,
        expires: tokens.expires,
        extras: {if (tokens.id != null) 'id': tokens.id!},
      );

  Future<void> restore() async {
    try {
      await _session.restore();
    } on SessionUnavailable {
      throw IdentityUnavailable();
    }
  }

  Future<void> login({bool register = false}) async {
    try {
      await _session.signIn(_issued(await gateway.login(register: register)));
    } catch (_) {
      await _session.discard();
      rethrow;
    }
  }

  /// Stores tokens obtained by an interactive gateway step (phone OTP verification).
  Future<void> signIn(AuthTokens tokens) => _session.signIn(_issued(tokens));

  Future<String> accessToken({bool force = false}) async {
    try {
      return await _session.accessToken(force: force);
    } on SessionUnavailable {
      throw IdentityUnavailable();
    } on SessionFailure {
      throw SessionExpired();
    }
  }

  /// Forces a token refresh now. The partner scope is derived on the server at
  /// token issue, so a new applicant needs a fresh token before partner calls.
  Future<void> refreshTokens() => accessToken(force: true);

  Future<Map<String, dynamic>> profile() => _request('GET');
  Future<Map<String, dynamic>> updateProfile(
    String name,
    String language,
    int version,
  ) =>
      _request('PATCH', {
        'displayName': name,
        'preferredLanguage': language,
        'version': version,
      });

  Future<List<Map<String, dynamic>>> addresses() async {
    final result = await _requestJson('GET', 'me/addresses');
    return (result as List<dynamic>)
        .map((entry) => entry as Map<String, dynamic>)
        .toList(growable: false);
  }

  Future<Map<String, dynamic>> createAddress({
    required String label,
    required String formattedAddress,
    required double latitude,
    required double longitude,
  }) async {
    if (label.trim().isEmpty ||
        label.length > 80 ||
        formattedAddress.trim().isEmpty ||
        formattedAddress.length > 500 ||
        !latitude.isFinite ||
        !longitude.isFinite ||
        latitude < -90 ||
        latitude > 90 ||
        longitude < -180 ||
        longitude > 180) {
      throw ArgumentError('Invalid address');
    }
    return (await _requestJson('POST', 'me/addresses', {
      'label': label.trim(),
      'formattedAddress': formattedAddress.trim(),
      'latitude': latitude,
      'longitude': longitude,
    }, {
      201
    })) as Map<String, dynamic>;
  }

  Future<void> deleteAddress(String id, int version) async {
    final pieces = id.split('-');
    if (pieces.map((s) => s.length).join(',') != '8,4,4,4,12' ||
        !RegExp(r'^[0-9a-fA-F]+').hasMatch(id.replaceAll('-', '')) ||
        id.replaceAll('-', '').length != 32 ||
        version < 0) {
      throw ArgumentError('Invalid address identity or version');
    }
    await _requestJson(
        'DELETE', 'me/addresses/$id?version=$version', null, {204});
  }

  Future<List<Map<String, dynamic>>> consents() async {
    final result = await _requestJson('GET', 'me/consents');
    return (result as List<dynamic>)
        .map((entry) => entry as Map<String, dynamic>)
        .toList(growable: false);
  }

  Future<Map<String, dynamic>> setConsent(String policyId, bool granted) async {
    final segments = policyId.split('-');
    if (segments.length != 5 ||
        segments.map((s) => s.length).join(',') != '8,4,4,4,12' ||
        !RegExp(r'^[0-9a-fA-F]+').hasMatch(policyId.replaceAll('-', '')) ||
        policyId.replaceAll('-', '').length != 32) {
      throw ArgumentError.value(policyId, 'policyId', 'Invalid policy ID');
    }
    return (await _requestJson(
            granted ? 'PUT' : 'DELETE', 'me/consents/$policyId'))
        as Map<String, dynamic>;
  }

  static const supportCategories = {
    'GENERAL',
    'ACCOUNT',
    'PRIVACY',
    'APP_PROBLEM',
  };

  Future<List<Map<String, dynamic>>> supportCases() async {
    final result = await _requestJson('GET', 'me/support/cases');
    return (result as List<dynamic>)
        .map((entry) => entry as Map<String, dynamic>)
        .toList(growable: false);
  }

  /// [idempotencyKey] must be reused when retrying the same submission so a
  /// timeout never creates a duplicate case.
  Future<Map<String, dynamic>> openSupportCase({
    required String category,
    required String message,
    required String idempotencyKey,
    String? rideId,
  }) async {
    final text = message.trim();
    if (!supportCategories.contains(category) ||
        text.isEmpty ||
        text.length > 2000 ||
        !RegExp(r'^[A-Za-z0-9_-]{16,64}$').hasMatch(idempotencyKey)) {
      throw ArgumentError('Invalid support case');
    }
    return (await _requestJson('POST', 'me/support/cases', {
      'category': category,
      'message': text,
      if (rideId != null) 'rideId': rideId
    }, {
      200,
      201
    }, {
      'Idempotency-Key': idempotencyKey
    })) as Map<String, dynamic>;
  }

  Future<Map<String, dynamic>> requestSupportEscalation(String caseId) async {
    if (!RegExp(
            r'^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$')
        .hasMatch(caseId)) {
      throw ArgumentError.value(caseId, 'caseId', 'Invalid case ID');
    }
    return (await _requestJson('POST', 'me/support/cases/$caseId/escalation'))
        as Map<String, dynamic>;
  }

  static final _uuidPattern = RegExp(
      r'^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$');

  static String _id(String value) {
    if (!_uuidPattern.hasMatch(value)) {
      throw ArgumentError.value(value, 'id', 'Invalid ID');
    }
    return value;
  }

  /// Partner application (ADR-018): the caller becomes OWNER of a new partner
  /// that stays hidden until KUNDE approves it. Refresh tokens afterwards.
  Future<Map<String, dynamic>> applyAsPartner(String displayName) async {
    final name = displayName.trim();
    if (name.isEmpty || name.length > 120) {
      throw ArgumentError.value(displayName, 'displayName', 'Invalid name');
    }
    return (await _requestJson(
            'POST', 'partner/applications', {'displayName': name}, {201}))
        as Map<String, dynamic>;
  }

  /// Partners the caller is staff of. A 403 means the token has no partner
  /// scope (not a partner yet), which is an empty list rather than an error.
  Future<List<Map<String, dynamic>>> partners() async {
    try {
      final result = await _requestJson('GET', 'partner/partners');
      return (result as List<dynamic>)
          .map((entry) => entry as Map<String, dynamic>)
          .toList(growable: false);
    } on IdentityApiError catch (error) {
      if (error.status == 403) return const [];
      rethrow;
    }
  }

  Future<List<Map<String, dynamic>>> partnerCategories() async {
    final result = await _requestJson('GET', 'partner/categories');
    return (result as List<dynamic>)
        .map((entry) => entry as Map<String, dynamic>)
        .toList(growable: false);
  }

  Future<List<Map<String, dynamic>>> partnerOfferings(String partnerId) async {
    final result = await _requestJson(
        'GET', 'partner/partners/${_id(partnerId)}/offerings');
    return (result as List<dynamic>)
        .map((entry) => entry as Map<String, dynamic>)
        .toList(growable: false);
  }

  /// [priceMinor] is the single final KZT price in tiyn (D-04), or null while
  /// the offering is only a draft.
  Future<Map<String, dynamic>> createPartnerOffering(
    String partnerId, {
    required String categoryId,
    required String kind,
    required String nameRu,
    required String nameKk,
    String? nameEn,
    int? priceMinor,
    required bool available,
  }) async =>
      (await _requestJson(
          'POST', 'partner/partners/${_id(partnerId)}/offerings', {
        'categoryId': _id(categoryId),
        'kind': kind,
        'nameRu': nameRu.trim(),
        'nameKk': nameKk.trim(),
        if (nameEn != null && nameEn.trim().isNotEmpty) 'nameEn': nameEn.trim(),
        'priceMinor': priceMinor,
        'availability': available ? 'AVAILABLE' : 'UNAVAILABLE',
      }, {
        201
      })) as Map<String, dynamic>;

  Future<Map<String, dynamic>> updatePartnerOffering(
    String partnerId,
    String offeringId, {
    required String nameRu,
    required String nameKk,
    String? nameEn,
    int? priceMinor,
    required bool available,
    required int version,
  }) async =>
      (await _requestJson('PATCH',
          'partner/partners/${_id(partnerId)}/offerings/${_id(offeringId)}', {
        'nameRu': nameRu.trim(),
        'nameKk': nameKk.trim(),
        'nameEn':
            (nameEn == null || nameEn.trim().isEmpty) ? null : nameEn.trim(),
        'priceMinor': priceMinor,
        'availability': available ? 'AVAILABLE' : 'UNAVAILABLE',
        'version': version,
      })) as Map<String, dynamic>;

  /// Publishing needs an APPROVED partner and a price; the server enforces it.
  Future<Map<String, dynamic>> setPartnerOfferingPublished(
    String partnerId,
    String offeringId, {
    required bool published,
    required int version,
  }) async =>
      (await _requestJson(
          'POST',
          'partner/partners/${_id(partnerId)}/offerings/${_id(offeringId)}/'
              '${published ? 'publish' : 'unpublish'}',
          {'version': version})) as Map<String, dynamic>;

  /// Authenticated JSON call for feature modules (Food). Same token handling,
  /// timeout and 401 behavior as the profile calls.
  Future<dynamic> authorizedJson(
    String method,
    String path, {
    Map<String, dynamic>? body,
    Set<int> expected = const {200},
    Map<String, String>? headers,
  }) =>
      _requestJson(method, path, body, expected, headers);

  /// Upload a bounded image to the authenticated API, with progress as chunks are sent.
  Future<dynamic> authorizedImage(
    String path, {
    required List<int> bytes,
    required String contentType,
    required String idempotencyKey,
    required void Function(double) onProgress,
  }) =>
      _requestJson('POST', path, null, const {200}, {
        'Content-Type': contentType,
        'Idempotency-Key': idempotencyKey,
      }, (uri) => ImageUploadRequest(uri, bytes, onProgress));

  Future<Map<String, dynamic>> _request(
    String method, [
    Map<String, dynamic>? body,
  ]) async =>
      (await _requestJson(method, 'me', body)) as Map<String, dynamic>;

  Future<dynamic> _requestJson(
    String method,
    String path, [
    Map<String, dynamic>? body,
    Set<int> expected = const {200},
    Map<String, String>? extraHeaders,
    http.BaseRequest Function(Uri)? buildRequest,
  ]) async {
    final target = apiBase.resolve(path);
    // The bearer token belongs to this API only: never send it to another origin or outside the API path.
    if (target.origin != apiBase.origin ||
        !target.path.startsWith(apiBase.path) ||
        target.userInfo.isNotEmpty) {
      throw ArgumentError.value(path, 'path', 'Not an API path');
    }
    final access = await accessToken();
    final request = buildRequest?.call(target) ?? http.Request(method, target);
    request.headers.addAll({
      'Authorization': 'Bearer $access',
      'Accept': 'application/json',
    });
    if (extraHeaders != null) request.headers.addAll(extraHeaders);
    if (body != null && request is http.Request) {
      request.headers['Content-Type'] = 'application/json';
      request.body = jsonEncode(body);
    }
    final http.Response response;
    try {
      response = await (() async =>
              http.Response.fromStream(await _client.send(request)))()
          .timeout(const Duration(seconds: 15));
    } on TimeoutException {
      throw IdentityUnavailable();
    } on http.ClientException {
      throw IdentityUnavailable();
    }
    if (response.statusCode == 401) {
      await _session.rejectIfCurrent(access);
      throw SessionExpired();
    }
    if (!expected.contains(response.statusCode)) {
      String? code;
      try {
        final decoded = jsonDecode(response.body);
        if (decoded is Map<String, dynamic> && decoded['code'] is String) {
          code = decoded['code'] as String;
        }
      } catch (_) {}
      throw IdentityApiError(response.statusCode, code);
    }
    if (response.statusCode == 204) return null;
    return jsonDecode(response.body);
  }

  Future<bool> logout() => _session.signOut(
        revoke: (stored) => usesPhoneOtp
            ? (gateway as SessionRevoker).revoke(stored.refresh)
            : gateway.logout(stored.extras['id']),
      );

  @override
  void dispose() {
    _session.removeListener(notifyListeners);
    _session.dispose();
    _client.close();
    super.dispose();
  }
}

class IdentityApiError implements Exception {
  IdentityApiError(this.status, [this.code]);
  final int status;

  /// Machine-readable API error code (for example `FOOD_MIN_ORDER_NOT_MET`), when the server sent one.
  final String? code;
}
