import 'dart:math';
import 'dart:typed_data';

import 'package:flutter/material.dart';
import 'package:image_picker/image_picker.dart';
import 'package:kunde_api/home_service_photos_api.dart';

import 'ride_strings.dart';

final class HomeServicePhotoDraft {
  HomeServicePhotoDraft(this.bytes, this.contentType, this.purpose)
      : idempotencyKey = _uuid();

  final Uint8List bytes;
  final String contentType;
  final String purpose;
  final String idempotencyKey;

  static String _uuid() {
    final random = Random.secure();
    final bytes = List.generate(16, (_) => random.nextInt(256));
    bytes[6] = (bytes[6] & 0x0f) | 0x40;
    bytes[8] = (bytes[8] & 0x3f) | 0x80;
    final hex = bytes.map((b) => b.toRadixString(16).padLeft(2, '0')).join();
    return '${hex.substring(0, 8)}-${hex.substring(8, 12)}-'
        '${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}';
  }
}

class HomeServicePhotoCapture extends StatelessWidget {
  const HomeServicePhotoCapture({
    required this.purposes,
    required this.onSelected,
    super.key,
  });

  final Set<String> purposes;
  final ValueChanged<HomeServicePhotoDraft> onSelected;

  Future<void> _pick(BuildContext context) async {
    final s = RideStrings(context);
    final source = await showModalBottomSheet<ImageSource>(
      context: context,
      showDragHandle: true,
      builder: (context) => SafeArea(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          children: [
            ListTile(
              leading: const Icon(Icons.photo_camera_outlined),
              title: Text(s.t('Камера', 'Камера', 'Camera')),
              onTap: () => Navigator.pop(context, ImageSource.camera),
            ),
            ListTile(
              leading: const Icon(Icons.photo_library_outlined),
              title: Text(s.t('Галерея', 'Галерея', 'Gallery')),
              onTap: () => Navigator.pop(context, ImageSource.gallery),
            ),
          ],
        ),
      ),
    );
    if (source == null || !context.mounted) return;
    final purpose = purposes.length == 1
        ? purposes.first
        : await showDialog<String>(
            context: context,
            builder: (context) => SimpleDialog(
              title: Text(s.t('Что на фото?', 'Фотода не бар?',
                  'What does the photo show?')),
              children: [
                for (final purpose in purposes)
                  SimpleDialogOption(
                    onPressed: () => Navigator.pop(context, purpose),
                    child: Text(homeServicePhotoPurpose(s, purpose)),
                  ),
              ],
            ),
          );
    if (purpose == null || !context.mounted) return;
    try {
      final file = await ImagePicker().pickImage(
        source: source,
        maxWidth: 1800,
        maxHeight: 1800,
        imageQuality: 85,
        requestFullMetadata: false,
      );
      if (file == null || !context.mounted) return;
      final length = await file.length();
      if (length < 8 || length > 8 * 1024 * 1024) throw const FormatException();
      final bytes = await file.readAsBytes();
      final png = bytes[0] == 0x89 &&
          bytes[1] == 0x50 &&
          bytes[2] == 0x4e &&
          bytes[3] == 0x47;
      final jpeg = bytes[0] == 0xff && bytes[1] == 0xd8 && bytes[2] == 0xff;
      if (!png && !jpeg) throw const FormatException();
      if (context.mounted) {
        onSelected(HomeServicePhotoDraft(
            bytes, png ? 'image/png' : 'image/jpeg', purpose));
      }
    } on Object {
      if (!context.mounted) return;
      ScaffoldMessenger.of(context).showSnackBar(SnackBar(
        content: Text(s.t(
          'Выберите фото JPEG или PNG до 8 МБ.',
          '8 МБ-қа дейінгі JPEG немесе PNG фотосын таңдаңыз.',
          'Choose a JPEG or PNG photo up to 8 MB.',
        )),
      ));
    }
  }

  @override
  Widget build(BuildContext context) {
    final s = RideStrings(context);
    return OutlinedButton.icon(
      onPressed: purposes.isEmpty ? null : () => _pick(context),
      icon: const Icon(Icons.add_a_photo_outlined),
      label: Text(s.t('Добавить фото', 'Фото қосу', 'Add photo')),
    );
  }
}

String homeServicePhotoPurpose(RideStrings s, String purpose) =>
    switch (purpose) {
      'PROBLEM' => s.t('Проблема', 'Мәселе', 'Problem'),
      'BEFORE' => s.t('До работы', 'Жұмысқа дейін', 'Before work'),
      'AFTER' => s.t('После работы', 'Жұмыстан кейін', 'After work'),
      'EXTRA' => s.t('Дополнительные работы', 'Қосымша жұмыстар', 'Extra work'),
      'GALLERY' => s.t('Фото услуги', 'Қызмет фотосы', 'Service photo'),
      'EVIDENCE' => s.t('Фото обращения', 'Өтініш фотосы', 'Case photo'),
      _ => s.t('Фото к отзыву', 'Пікір фотосы', 'Review photo'),
    };

class HomeServicePhotoPanel extends StatefulWidget {
  const HomeServicePhotoPanel({
    required this.api,
    required this.path,
    this.purposes = const {},
    this.initial = const [],
    this.executor = false,
    this.moderator = false,
    this.availability,
    super.key,
  });

  final HomeServicePhotosApi api;
  final String path;
  final Set<String> purposes;
  final List<HomeServicePhotoDraft> initial;
  final bool executor;
  final bool moderator;
  final Future<bool>? availability;

  @override
  State<HomeServicePhotoPanel> createState() => _HomeServicePhotoPanelState();
}

class _HomeServicePhotoPanelState extends State<HomeServicePhotoPanel> {
  late final _available =
      (widget.availability ?? widget.api.available()).onError((_, __) => false);
  late final _drafts = List<HomeServicePhotoDraft>.of(widget.initial);
  Future<List<HomeServicePhoto>>? _photos;
  HomeServicePhotoDraft? _sending;
  double _progress = 0;
  bool _editing = false;
  bool _failed = false;

  @override
  void initState() {
    super.initState();
    if (widget.initial.isNotEmpty) {
      WidgetsBinding.instance.addPostFrameCallback((_) => _upload());
    }
  }

  void _reload() {
    final request = widget.api.list(widget.path);
    setState(() {
      _photos = request;
    });
  }

  Future<void> _upload() async {
    if (!mounted || _sending != null || _drafts.isEmpty) return;
    setState(() => _failed = false);
    while (mounted && _drafts.isNotEmpty) {
      final draft = _drafts.first;
      setState(() {
        _sending = draft;
        _progress = 0;
      });
      try {
        await widget.api.upload(
          widget.path,
          bytes: draft.bytes,
          contentType: draft.contentType,
          idempotencyKey: draft.idempotencyKey,
          purpose: widget.executor ? draft.purpose : null,
          onProgress: (progress) {
            if (mounted && _sending == draft)
              setState(() => _progress = progress);
          },
        );
        if (!mounted) return;
        setState(() => _drafts.remove(draft));
      } on Object {
        if (mounted) setState(() => _failed = true);
        break;
      } finally {
        if (mounted) setState(() => _sending = null);
      }
    }
    if (mounted) _reload();
  }

  Future<void> _change(Future<void> Function() action) async {
    if (_editing) return;
    final s = RideStrings(context);
    setState(() => _editing = true);
    try {
      await action();
      if (mounted) _reload();
    } on Object {
      if (mounted) {
        ScaffoldMessenger.of(context)
            .showSnackBar(SnackBar(content: Text(s.error)));
      }
    } finally {
      if (mounted) setState(() => _editing = false);
    }
  }

  Future<void> _delete(HomeServicePhoto photo) async {
    final s = RideStrings(context);
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(
            s.t('Удалить фото?', 'Фотоны жою керек пе?', 'Delete the photo?')),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context, false),
            child: Text(s.t('Отмена', 'Бас тарту', 'Cancel')),
          ),
          FilledButton(
            onPressed: () => Navigator.pop(context, true),
            child: Text(s.t('Удалить', 'Жою', 'Delete')),
          ),
        ],
      ),
    );
    if (confirmed == true && mounted) {
      await _change(() => widget.api.delete(widget.path, photo.id));
    }
  }

  Future<void> _preview(HomeServicePhoto photo) async {
    final s = RideStrings(context);
    final preview = widget.api
        .signedRead(widget.path, photo.id)
        .then((uri) => NetworkImage(uri.toString()));
    await showDialog<void>(
      context: context,
      builder: (context) => Dialog(
        clipBehavior: Clip.antiAlias,
        child: ConstrainedBox(
          constraints: const BoxConstraints(maxWidth: 560),
          child: FutureBuilder<NetworkImage>(
            future: preview,
            builder: (context, snapshot) {
              if (snapshot.hasError)
                return Padding(
                  padding: const EdgeInsets.all(24),
                  child: Text(s.error),
                );
              if (!snapshot.hasData) {
                return const SizedBox(
                  height: 200,
                  child: Center(child: CircularProgressIndicator()),
                );
              }
              return InteractiveViewer(
                child: Image(
                  image: snapshot.data!,
                  fit: BoxFit.contain,
                  semanticLabel: homeServicePhotoPurpose(s, photo.purpose),
                  errorBuilder: (_, __, ___) => Padding(
                    padding: const EdgeInsets.all(24),
                    child: Text(s.error),
                  ),
                ),
              );
            },
          ),
        ),
      ),
    );
    try {
      await (await preview).evict();
    } on Object {
      // The dialog already shows a failed access check or download.
    }
  }

  @override
  Widget build(BuildContext context) {
    final s = RideStrings(context);
    final retry = s.t('Повторить', 'Қайталау', 'Retry');
    return FutureBuilder<bool>(
      future: _available,
      builder: (context, ready) {
        if (ready.data != true && widget.initial.isEmpty)
          return const SizedBox.shrink();
        return ExpansionTile(
          leading: const Icon(Icons.photo_library_outlined),
          title: Text(s.t('Фотографии', 'Фотолар', 'Photos')),
          initiallyExpanded: widget.initial.isNotEmpty,
          onExpansionChanged: (open) {
            if (open && _photos == null) _reload();
          },
          children: [
            FutureBuilder<List<HomeServicePhoto>>(
              future: _photos,
              builder: (context, snapshot) {
                if (snapshot.hasError) {
                  return TextButton(onPressed: _reload, child: Text(retry));
                }
                if (!snapshot.hasData) {
                  return const LinearProgressIndicator();
                }
                if (snapshot.data!.isEmpty) {
                  return Padding(
                    padding: const EdgeInsets.all(16),
                    child: Text(s.t('Фотографий пока нет', 'Фотолар әзірге жоқ',
                        'No photos yet')),
                  );
                }
                return Column(
                  children: [
                    for (final photo in snapshot.data!)
                      ListTile(
                        title: Text(homeServicePhotoPurpose(s, photo.purpose)),
                        leading: const Icon(Icons.image_outlined),
                        subtitle: switch (photo.moderation) {
                          'PENDING' => Text(
                              s.t('На проверке', 'Тексерілуде', 'In review')),
                          'HIDDEN' =>
                            Text(s.t('Скрыто', 'Жасырылған', 'Hidden')),
                          _ => null,
                        },
                        onTap: () => _preview(photo),
                        trailing: widget.moderator
                            ? PopupMenuButton<String>(
                                enabled: !_editing,
                                onSelected: (decision) => _change(() => widget
                                    .api
                                    .moderate(widget.path, photo.id, decision)),
                                itemBuilder: (context) => [
                                  PopupMenuItem(
                                      value: 'PUBLISHED',
                                      child: Text(s.t('Опубликовать',
                                          'Жариялау', 'Publish'))),
                                  PopupMenuItem(
                                      value: 'HIDDEN',
                                      child: Text(
                                          s.t('Скрыть', 'Жасыру', 'Hide'))),
                                ],
                              )
                            : widget.purposes.contains(photo.purpose)
                                ? IconButton(
                                    onPressed:
                                        _editing ? null : () => _delete(photo),
                                    tooltip: s.t('Удалить фото', 'Фотоны жою',
                                        'Delete photo'),
                                    icon: const Icon(Icons.delete_outline),
                                  )
                                : null,
                      ),
                  ],
                );
              },
            ),
            for (final draft in _drafts)
              ListTile(
                leading: Image.memory(draft.bytes,
                    width: 48, height: 48, cacheWidth: 96, fit: BoxFit.cover),
                title: Text(homeServicePhotoPurpose(s, draft.purpose)),
                subtitle: _sending == draft
                    ? LinearProgressIndicator(
                        value: _progress < 1 ? _progress : null)
                    : _failed
                        ? Text(s.error)
                        : null,
                trailing: _sending == null
                    ? IconButton(
                        onPressed: () => setState(() => _drafts.remove(draft)),
                        tooltip: s.t('Убрать фото', 'Фотоны алып тастау',
                            'Remove photo'),
                        icon: const Icon(Icons.close),
                      )
                    : null,
              ),
            if (_sending == null && _drafts.isNotEmpty)
              FilledButton(
                onPressed: _upload,
                child: Text(
                    _failed ? retry : s.t('Загрузить', 'Жүктеу', 'Upload')),
              ),
            if (_sending == null &&
                _drafts.isEmpty &&
                widget.purposes.isNotEmpty)
              HomeServicePhotoCapture(
                purposes: widget.purposes,
                onSelected: (draft) => setState(() {
                  _failed = false;
                  _drafts.add(draft);
                }),
              ),
          ],
        );
      },
    );
  }
}
