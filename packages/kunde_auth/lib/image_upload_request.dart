import 'package:http/http.dart' as http;

class ImageUploadRequest extends http.BaseRequest {
  ImageUploadRequest(Uri uri, this.bytes, this.onProgress)
    : super('POST', uri) {
    contentLength = bytes.length;
    followRedirects = false;
  }

  final List<int> bytes;
  final void Function(double) onProgress;

  @override
  http.ByteStream finalize() {
    super.finalize();
    return http.ByteStream(_chunks());
  }

  Stream<List<int>> _chunks() async* {
    const chunkSize = 64 * 1024;
    for (var offset = 0; offset < bytes.length; offset += chunkSize) {
      final end = offset + chunkSize < bytes.length
          ? offset + chunkSize
          : bytes.length;
      yield bytes.sublist(offset, end);
      onProgress(end / bytes.length);
    }
  }
}
