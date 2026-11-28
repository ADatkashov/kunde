import 'dart:math';

import 'package:flutter/material.dart';

import 'ride_strings.dart';

/// Transport adapter so every app can reuse the panel with its own session (consumer, executor, partner, admin).
typedef DisputeRequest = Future<dynamic> Function(
  String method,
  String path, {
  Map<String, dynamic>? body,
  Map<String, String>? headers,
  Set<int> expected,
});

const homeServiceDisputeKinds = <String>[
  'QUALITY',
  'NO_SHOW',
  'INCOMPLETE_WORK',
  'UNAGREED_EXTRA_COST',
  'WARRANTY',
  'OTHER',
];

const homeServiceDisputeResolutions = <String>[
  'CUSTOMER_FAVOR',
  'PARTNER_FAVOR',
  'PARTIAL',
  'NO_ACTION',
];

String _uuid() {
  final random = Random.secure();
  final bytes = List.generate(16, (_) => random.nextInt(256));
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  final hex = bytes.map((b) => b.toRadixString(16).padLeft(2, '0')).join();
  return '${hex.substring(0, 8)}-${hex.substring(8, 12)}-'
      '${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}';
}

String disputeKindLabel(RideStrings s, String kind) => switch (kind) {
      'QUALITY' => s.t('Качество работы', 'Жұмыс сапасы', 'Work quality'),
      'NO_SHOW' =>
        s.t('Мастер не пришёл', 'Шебер келмеді', 'Master did not arrive'),
      'INCOMPLETE_WORK' =>
        s.t('Работа не завершена', 'Жұмыс аяқталмаған', 'Work not finished'),
      'UNAGREED_EXTRA_COST' => s.t('Несогласованные расходы',
          'Келісілмеген шығындар', 'Unagreed extra cost'),
      'WARRANTY' => s.t('Гарантийный случай', 'Кепілдік жағдайы', 'Warranty'),
      _ => s.t('Другое', 'Басқа', 'Other'),
    };

String disputeResolutionLabel(RideStrings s, String resolution) =>
    switch (resolution) {
      'CUSTOMER_FAVOR' =>
        s.t('В пользу клиента', 'Клиент пайдасына', 'In favour of customer'),
      'PARTNER_FAVOR' =>
        s.t('В пользу партнёра', 'Серіктес пайдасына', 'In favour of partner'),
      'PARTIAL' => s.t('Частично', 'Iшiнара', 'Partially'),
      _ => s.t('Без действий', 'Әрекетсіз', 'No action'),
    };

/// Disputes and warranty claims of one order. [path] is the role's `.../disputes` endpoint.
/// Only the customer opens; only Admin decides. A decision is a record: it never changes the order or its price.
class HomeServiceDisputePanel extends StatefulWidget {
  const HomeServiceDisputePanel({
    required this.request,
    required this.path,
    required this.canOpen,
    this.canResolve = false,
    super.key,
  });

  final DisputeRequest request;
  final String path;
  final bool canOpen;
  final bool canResolve;

  @override
  State<HomeServiceDisputePanel> createState() =>
      _HomeServiceDisputePanelState();
}

class _HomeServiceDisputePanelState extends State<HomeServiceDisputePanel> {
  List<Map<String, dynamic>> _items = const [];
  String? _openId;
  Map<String, dynamic>? _detail;
  bool _loading = true;
  bool _failed = false;
  bool _busy = false;
  final _reply = TextEditingController();

  @override
  void initState() {
    super.initState();
    _load();
  }

  @override
  void dispose() {
    _reply.dispose();
    super.dispose();
  }

  Future<dynamic> _call(
    String method,
    String path, {
    Map<String, dynamic>? body,
    Map<String, String>? headers,
    Set<int> expected = const {200},
  }) =>
      widget.request(method, path,
          body: body, headers: headers, expected: expected);

  Future<void> _load() async {
    setState(() {
      _loading = true;
      _failed = false;
    });
    try {
      final list = await _call('GET', widget.path) as List;
      if (!mounted) return;
      setState(() {
        _items = list.cast<Map<String, dynamic>>();
        _loading = false;
      });
    } catch (_) {
      if (mounted) {
        setState(() {
          _loading = false;
          _failed = true;
        });
      }
    }
  }

  Future<void> _expand(String id) async {
    if (_openId == id) {
      setState(() => _openId = null);
      return;
    }
    setState(() {
      _openId = id;
      _detail = null;
    });
    try {
      final detail =
          await _call('GET', '${widget.path}/$id') as Map<String, dynamic>;
      if (mounted && _openId == id) setState(() => _detail = detail);
    } catch (_) {
      if (mounted) setState(() => _failed = true);
    }
  }

  Future<void> _send(String id) async {
    final text = _reply.text.trim();
    if (text.isEmpty || _busy) return;
    setState(() => _busy = true);
    try {
      final detail = await _call(
        'POST',
        '${widget.path}/$id/messages',
        body: {'body': text},
      ) as Map<String, dynamic>;
      _reply.clear();
      if (mounted) setState(() => _detail = detail);
    } catch (_) {
      if (mounted) setState(() => _failed = true);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _resolve(String id, String resolution, int version) async {
    final text = _reply.text.trim();
    if (text.length < 3 || _busy) return;
    setState(() => _busy = true);
    try {
      final detail = await _call(
        'POST',
        '${widget.path}/$id/resolution',
        body: {
          'resolution': resolution,
          'note': text,
          'expectedVersion': version,
        },
      ) as Map<String, dynamic>;
      _reply.clear();
      if (mounted) setState(() => _detail = detail);
      await _load();
    } catch (_) {
      if (mounted) setState(() => _failed = true);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _open() async {
    final created = await showModalBottomSheet<bool>(
      context: context,
      isScrollControlled: true,
      showDragHandle: true,
      builder: (_) => _OpenSheet(request: _call, path: widget.path),
    );
    if (created == true && mounted) await _load();
  }

  @override
  Widget build(BuildContext context) {
    final s = RideStrings(context);
    final theme = Theme.of(context);
    if (_loading) return const SizedBox.shrink();
    // Read-only roles see the card only when there is something to read.
    if (!widget.canOpen && _items.isEmpty) {
      return const SizedBox.shrink();
    }
    return Card(
      key: const ValueKey('dispute-panel'),
      margin: const EdgeInsets.symmetric(vertical: 8),
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              s.t('Проблема с заказом', 'Тапсырыспен мәселе',
                  'Problem with the order'),
              style: theme.textTheme.titleMedium,
            ),
            if (_failed)
              Row(
                children: [
                  Expanded(
                    child: Text(s.t('Не удалось загрузить', 'Жүктелмеді',
                        'Could not load')),
                  ),
                  TextButton(
                    key: const ValueKey('dispute-retry'),
                    onPressed: _load,
                    child: Text(s.t('Повторить', 'Қайталау', 'Retry')),
                  ),
                ],
              ),
            for (final dispute in _items) _item(context, s, dispute),
            if (widget.canOpen)
              Padding(
                padding: const EdgeInsets.only(top: 8),
                child: OutlinedButton.icon(
                  key: const ValueKey('dispute-open'),
                  onPressed: _open,
                  icon: const Icon(Icons.report_problem_outlined),
                  label: Text(s.t('Сообщить о проблеме',
                      'Мәселе туралы хабарлау', 'Report a problem')),
                ),
              ),
          ],
        ),
      ),
    );
  }

  Widget _item(BuildContext context, RideStrings s, Map<String, dynamic> d) {
    final id = d['id'] as String;
    final resolved = d['status'] == 'RESOLVED';
    final expanded = _openId == id;
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        ListTile(
          key: ValueKey('dispute-$id'),
          contentPadding: EdgeInsets.zero,
          title: Text(disputeKindLabel(s, d['kind'] as String)),
          subtitle: Text(resolved
              ? disputeResolutionLabel(s, d['resolution'] as String)
              : s.t('На рассмотрении', 'Қарастырылуда', 'Under review')),
          trailing: Icon(expanded ? Icons.expand_less : Icons.expand_more),
          onTap: () => _expand(id),
        ),
        if (expanded) _expandedBody(context, s, id, resolved),
      ],
    );
  }

  Widget _expandedBody(
      BuildContext context, RideStrings s, String id, bool resolved) {
    final detail = _detail;
    if (detail == null) {
      return const Padding(
        padding: EdgeInsets.all(8),
        child: LinearProgressIndicator(),
      );
    }
    final dispute = detail['dispute'] as Map<String, dynamic>;
    final messages = (detail['messages'] as List).cast<Map<String, dynamic>>();
    return Column(
      crossAxisAlignment: CrossAxisAlignment.start,
      children: [
        Text('${dispute['description']}'),
        if (resolved && dispute['resolutionNote'] != null)
          Padding(
            padding: const EdgeInsets.only(top: 6),
            child: Text(
              '${s.t('Решение', 'Шешім', 'Decision')}: ${dispute['resolutionNote']}',
              style: const TextStyle(fontWeight: FontWeight.w600),
            ),
          ),
        for (final m in messages)
          Padding(
            padding: const EdgeInsets.only(top: 4),
            child: Text('${m['authorRole']}: ${m['body']}'),
          ),
        if (!resolved)
          Padding(
            padding: const EdgeInsets.only(top: 8),
            child: TextField(
              key: const ValueKey('dispute-reply'),
              controller: _reply,
              maxLength: 2000,
              minLines: 1,
              maxLines: 4,
              decoration: InputDecoration(
                labelText: s.t('Сообщение', 'Хабарлама', 'Message'),
              ),
            ),
          ),
        if (!resolved)
          Wrap(
            spacing: 8,
            children: [
              FilledButton(
                key: const ValueKey('dispute-send'),
                onPressed: _busy ? null : () => _send(id),
                child: Text(s.t('Отправить', 'Жіберу', 'Send')),
              ),
              if (widget.canResolve)
                for (final r in homeServiceDisputeResolutions)
                  OutlinedButton(
                    key: ValueKey('dispute-resolve-$r'),
                    onPressed: _busy
                        ? null
                        : () => _resolve(
                            id, r, (dispute['version'] as num).toInt()),
                    child: Text(disputeResolutionLabel(s, r)),
                  ),
            ],
          ),
      ],
    );
  }
}

class _OpenSheet extends StatefulWidget {
  const _OpenSheet({required this.request, required this.path});

  final DisputeRequest request;
  final String path;

  @override
  State<_OpenSheet> createState() => _OpenSheetState();
}

class _OpenSheetState extends State<_OpenSheet> {
  final _text = TextEditingController();
  final _key = _uuid();
  String _kind = 'QUALITY';
  bool _busy = false;
  String? _error;

  @override
  void dispose() {
    _text.dispose();
    super.dispose();
  }

  Future<void> _submit(RideStrings s) async {
    if (_text.text.trim().isEmpty || _busy) return;
    setState(() {
      _busy = true;
      _error = null;
    });
    try {
      await widget.request(
        'POST',
        widget.path,
        body: {'kind': _kind, 'description': _text.text.trim()},
        headers: {'Idempotency-Key': _key},
        expected: const {200, 201},
      );
      if (mounted) Navigator.of(context).pop(true);
    } catch (_) {
      if (mounted) {
        setState(() {
          _busy = false;
          _error = s.t(
              'Не удалось отправить. Этот вид обращения может быть недоступен на текущем этапе заказа.',
              'Жіберілмеді. Мұндай өтініш тапсырыстың қазіргі кезеңінде қолжетімсіз болуы мүмкін.',
              'Could not send. This kind of claim may be unavailable at the current order stage.');
        });
      }
    }
  }

  @override
  Widget build(BuildContext context) {
    final s = RideStrings(context);
    return Padding(
      padding: EdgeInsets.fromLTRB(
          16, 0, 16, MediaQuery.viewInsetsOf(context).bottom + 16),
      child: SingleChildScrollView(
        child: Column(
          mainAxisSize: MainAxisSize.min,
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              s.t('Сообщить о проблеме', 'Мәселе туралы хабарлау',
                  'Report a problem'),
              style: Theme.of(context).textTheme.titleLarge,
            ),
            const SizedBox(height: 12),
            Wrap(
              spacing: 8,
              runSpacing: 8,
              children: [
                for (final kind in homeServiceDisputeKinds)
                  ChoiceChip(
                    key: ValueKey('dispute-kind-$kind'),
                    label: Text(disputeKindLabel(s, kind)),
                    selected: _kind == kind,
                    onSelected: (_) => setState(() => _kind = kind),
                  ),
              ],
            ),
            const SizedBox(height: 12),
            TextField(
              key: const ValueKey('dispute-description'),
              controller: _text,
              maxLength: 2000,
              minLines: 3,
              maxLines: 6,
              onChanged: (_) => setState(() {}),
              decoration: InputDecoration(
                labelText:
                    s.t('Опишите проблему', 'Мәселені сипаттаңыз', 'Describe'),
              ),
            ),
            if (_error != null)
              Text(_error!,
                  style: TextStyle(color: Theme.of(context).colorScheme.error)),
            const SizedBox(height: 8),
            SizedBox(
              width: double.infinity,
              child: FilledButton(
                key: const ValueKey('dispute-submit'),
                onPressed: _busy || _text.text.trim().isEmpty
                    ? null
                    : () => _submit(s),
                child: Text(s.t('Отправить', 'Жіберу', 'Send')),
              ),
            ),
          ],
        ),
      ),
    );
  }
}
