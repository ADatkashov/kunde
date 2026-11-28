/// Transport adapter so every app reuses the Home Services panels with its own session (consumer, executor, partner, admin).
typedef HomeServiceRequest = Future<dynamic> Function(
  String method,
  String path, {
  Map<String, dynamic>? body,
  Map<String, String>? headers,
  Set<int> expected,
});
