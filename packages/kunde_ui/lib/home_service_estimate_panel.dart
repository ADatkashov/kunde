import 'dart:math';

import 'package:flutter/material.dart';
import 'package:kunde_localization/kunde_formats.dart';

import 'home_service_dispute_panel.dart' show DisputeRequest;
import 'ride_strings.dart';

/// Who is looking: the master proposes and withdraws, the customer decides, everyone else only reads.
enum EstimateRole { customer, executor, reader }

String _uuid() {
  final random = Random.secure();
  final bytes = List.generate(16, (_) => random.nextInt(256));
  bytes[6] = (bytes[6] & 0x0f) | 0x40;
  bytes[8] = (bytes[8] & 0x3f) | 0x80;
  final hex = bytes.map((b) => b.toRadixString(16).padLeft(2, '0')).join();
  return '${hex.substring(0, 8)}-${hex.substring(8, 12)}-'
      '${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}';
}

/// Diagnostics, estimates and extra work of one order. Totals always come from the server; the form only previews them.
/// The master cannot change the price: a proposal counts only after the customer accepts it.
class HomeServiceEstimatePanel extends StatefulWidget {
  const HomeServiceEstimatePanel({
    required this.request,
    required this.path,
    required this.role,
    this.canPropose = false,
    super.key,
  });

  final DisputeRequest request;
  final String path;
  final EstimateRole role;

  /// Executor only: the order is at a stage where a proposal is accepted (after arrival, before completion).
  final bool canPropose;

  @override
  State<HomeServiceEstimatePanel> createState() =>
      _HomeServiceEstimatePanelState();
}

class _HomeServiceEstimatePanelState extends State<HomeServiceEstimatePanel> {
  Map<String, dynamic>? _data;
  bool _loading = true;
  bool _failed = false;
  bool _busy = false;

  @override
  void initState() {
    super.initState();
    _load();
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
      final data = await _call('GET', widget.path) as Map<String, dynamic>;
      if (mounted) setState(() => _data = data);
    } catch (_) {
      if (mounted) setState(() => _failed = true);
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  Future<void> _act(String path, Map<String, dynamic> body) async {
    if (_busy) return;
    setState(() => _busy = true);
    try {
      final data =
          await _call('POST', path, body: body) as Map<String, dynamic>;
      if (mounted) setState(() => _data = data);
    } catch (_) {
      // A stale version or a closed order: reload shows the real state.
      await _load();
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<void> _propose() async {
    final done = await showModalBottomSheet<bool>(
      context: context,
      isScrollControlled: true,
      showDragHandle: true,
      builder: (_) => _ProposeSheet(request: _call, path: widget.path),
    );
    if (done == true && mounted) await _load();
  }

  String _money(BuildContext context, num minor) =>
      KundeFormats.money(minor.toInt(), 'KZT', Localizations.localeOf(context));

  @override
  Widget build(BuildContext context) {
    final s = RideStrings(context);
    final theme = Theme.of(context);
    if (_loading && _data == null) return const SizedBox.shrink();
    final data = _data;
    final estimates = data == null
        ? const <Map<String, dynamic>>[]
        : (data['estimates'] as List).cast<Map<String, dynamic>>();
    // Read-only roles, and anyone with nothing to show, see the card only when there is history or a failure worth retrying.
    if (!widget.canPropose &&
        estimates.isEmpty &&
        (!_failed || widget.role == EstimateRole.reader)) {
      return const SizedBox.shrink();
    }
    final summary = data?['summary'] as Map<String, dynamic>?;
    return Card(
      key: const ValueKey('estimate-panel'),
      margin: const EdgeInsets.symmetric(vertical: 8),
      child: Padding(
        padding: const EdgeInsets.all(16),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Text(
              s.t('Смета и дополнительные работы',
                  'Смета және қосымша жұмыстар', 'Estimate and extra work'),
              style: theme.textTheme.titleMedium,
            ),
            if (_failed)
              Row(children: [
                Expanded(
                    child: Text(s.t('Не удалось загрузить', 'Жүктелмеді',
                        'Could not load'))),
                TextButton(
                  key: const ValueKey('estimate-retry'),
                  onPressed: _load,
                  child: Text(s.t('Повторить', 'Қайталау', 'Retry')),
                ),
              ]),
            if (summary != null) ...[
              const SizedBox(height: 8),
              _line(s.t('Стоимость заказа', 'Тапсырыс құны', 'Order price'),
                  _money(context, summary['basePriceMinor'] as num)),
              if ((summary['acceptedExtraMinor'] as num) > 0)
                _line(
                    s.t('Согласованные доп. работы',
                        'Келісілген қосымша жұмыстар', 'Approved extra work'),
                    _money(context, summary['acceptedExtraMinor'] as num)),
              _line(s.t('Итого', 'Барлығы', 'Total'),
                  _money(context, summary['finalPriceMinor'] as num),
                  key: const ValueKey('estimate-final'), bold: true),
            ],
            for (final e in estimates) _estimate(context, s, e),
            if (widget.role == EstimateRole.executor && widget.canPropose)
              Padding(
                padding: const EdgeInsets.only(top: 8),
                child: OutlinedButton.icon(
                  key: const ValueKey('estimate-propose'),
                  onPressed: _busy ? null : _propose,
                  icon: const Icon(Icons.request_quote_outlined),
                  label: Text(s.t('Предложить смету', 'Смета ұсыну',
                      'Propose an estimate')),
                ),
              ),
          ],
        ),
      ),
    );
  }

  Widget _line(String label, String value, {Key? key, bool bold = false}) {
    final style = bold ? const TextStyle(fontWeight: FontWeight.w700) : null;
    return Padding(
      key: key,
      padding: const EdgeInsets.symmetric(vertical: 2),
      child: Row(children: [
        Expanded(child: Text(label, style: style)),
        Text(value, style: style),
      ]),
    );
  }

  Widget _estimate(
      BuildContext context, RideStrings s, Map<String, dynamic> e) {
    final id = e['id'] as String;
    final status = e['status'] as String;
    final items = (e['items'] as List).cast<Map<String, dynamic>>();
    return Container(
      key: ValueKey('estimate-$id'),
      margin: const EdgeInsets.only(top: 12),
      padding: const EdgeInsets.all(12),
      decoration: BoxDecoration(
        border: Border.all(color: Theme.of(context).colorScheme.outlineVariant),
        borderRadius: BorderRadius.circular(16),
      ),
      child: Column(
        crossAxisAlignment: CrossAxisAlignment.start,
        children: [
          Text(
            '${e['kind'] == 'DIAGNOSTIC' ? s.t('Диагностика', 'Диагностика', 'Diagnostics') : s.t('Доп. работы', 'Қосымша жұмыстар', 'Extra work')} · ${_statusLabel(s, status)}',
            style: Theme.of(context).textTheme.titleSmall,
          ),
          Text('${e['reason']}'),
          for (final item in items)
            _line('${item['title']} × ${item['quantity']}',
                _money(context, item['lineTotalMinor'] as num)),
          _line(s.t('Сумма', 'Сома', 'Sum'),
              _money(context, e['totalMinor'] as num),
              bold: true),
          if (e['decisionNote'] != null) Text('${e['decisionNote']}'),
          if (status == 'PENDING' && widget.role == EstimateRole.customer)
            Wrap(spacing: 8, children: [
              FilledButton(
                key: ValueKey('estimate-accept-$id'),
                onPressed: _busy
                    ? null
                    : () => _act('${widget.path}/$id/decision', {
                          'action': 'ACCEPT',
                          'expectedVersion': e['version'],
                        }),
                child: Text(s.t('Согласовать', 'Келісу', 'Approve')),
              ),
              OutlinedButton(
                key: ValueKey('estimate-reject-$id'),
                onPressed: _busy
                    ? null
                    : () => _act('${widget.path}/$id/decision', {
                          'action': 'REJECT',
                          'expectedVersion': e['version'],
                        }),
                child: Text(s.t('Отклонить', 'Қабылдамау', 'Decline')),
              ),
            ]),
          if (status == 'PENDING' && widget.role == EstimateRole.executor)
            TextButton(
              key: ValueKey('estimate-withdraw-$id'),
              onPressed:
                  _busy ? null : () => _act('${widget.path}/$id/withdraw', {}),
              child: Text(s.t('Отозвать', 'Қайтарып алу', 'Withdraw')),
            ),
        ],
      ),
    );
  }

  String _statusLabel(RideStrings s, String status) => switch (status) {
        'PENDING' => s.t('ждёт решения клиента', 'клиент шешімін күтуде',
            'awaiting the customer'),
        'ACCEPTED' => s.t('согласовано', 'келісілді', 'approved'),
        'REJECTED' => s.t('отклонено', 'қабылданбады', 'declined'),
        _ => s.t('отозвано', 'қайтарылды', 'withdrawn'),
      };
}

class _ItemDraft {
  final title = TextEditingController();
  final quantity = TextEditingController(text: '1');
  final price = TextEditingController();

  void dispose() {
    title.dispose();
    quantity.dispose();
    price.dispose();
  }
}

class _ProposeSheet extends StatefulWidget {
  const _ProposeSheet({required this.request, required this.path});

  final DisputeRequest request;
  final String path;

  @override
  State<_ProposeSheet> createState() => _ProposeSheetState();
}

class _ProposeSheetState extends State<_ProposeSheet> {
  final _reason = TextEditingController();
  final _items = [_ItemDraft()];
  final _key = _uuid();
  String _kind = 'EXTRA_WORK';
  bool _busy = false;
  bool _failed = false;

  @override
  void dispose() {
    _reason.dispose();
    for (final item in _items) {
      item.dispose();
    }
    super.dispose();
  }

  /// Whole tenge entered by the master, sent as minor units. The server recomputes every total.
  List<Map<String, dynamic>>? _payload() {
    final result = <Map<String, dynamic>>[];
    for (final item in _items) {
      final qty = int.tryParse(item.quantity.text.trim());
      final tenge = int.tryParse(item.price.text.trim());
      if (item.title.text.trim().isEmpty ||
          qty == null ||
          qty < 1 ||
          tenge == null ||
          tenge < 1) {
        return null;
      }
      result.add({
        'title': item.title.text.trim(),
        'quantity': qty,
        'unitPriceMinor': tenge * 100,
      });
    }
    return result;
  }

  bool get _valid => _reason.text.trim().length >= 3 && _payload() != null;

  Future<void> _submit() async {
    final payload = _payload();
    if (payload == null || _busy) return;
    setState(() {
      _busy = true;
      _failed = false;
    });
    try {
      await widget.request(
        'POST',
        widget.path,
        body: {
          'kind': _kind,
          'reason': _reason.text.trim(),
          'items': payload,
        },
        headers: {'Idempotency-Key': _key},
        expected: const {200, 201},
      );
      if (mounted) Navigator.of(context).pop(true);
    } catch (_) {
      if (mounted) {
        setState(() {
          _busy = false;
          _failed = true;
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
            Text(s.t('Предложить смету', 'Смета ұсыну', 'Propose an estimate'),
                style: Theme.of(context).textTheme.titleLarge),
            const SizedBox(height: 8),
            Wrap(spacing: 8, children: [
              for (final kind in const ['DIAGNOSTIC', 'EXTRA_WORK'])
                ChoiceChip(
                  key: ValueKey('estimate-kind-$kind'),
                  label: Text(kind == 'DIAGNOSTIC'
                      ? s.t('Диагностика', 'Диагностика', 'Diagnostics')
                      : s.t('Доп. работы', 'Қосымша жұмыстар', 'Extra work')),
                  selected: _kind == kind,
                  onSelected: (_) => setState(() => _kind = kind),
                ),
            ]),
            TextField(
              key: const ValueKey('estimate-reason'),
              controller: _reason,
              maxLength: 1000,
              onChanged: (_) => setState(() {}),
              decoration: InputDecoration(
                  labelText: s.t('Что найдено и что нужно сделать',
                      'Не табылды және не істеу керек', 'Findings and work')),
            ),
            for (var i = 0; i < _items.length; i++)
              Row(children: [
                Expanded(
                  flex: 3,
                  child: TextField(
                    key: ValueKey('estimate-title-$i'),
                    controller: _items[i].title,
                    onChanged: (_) => setState(() {}),
                    decoration: InputDecoration(
                        labelText: s.t('Позиция', 'Позиция', 'Item')),
                  ),
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: TextField(
                    key: ValueKey('estimate-qty-$i'),
                    controller: _items[i].quantity,
                    keyboardType: TextInputType.number,
                    onChanged: (_) => setState(() {}),
                    decoration: InputDecoration(
                        labelText: s.t('Кол-во', 'Саны', 'Qty')),
                  ),
                ),
                const SizedBox(width: 8),
                Expanded(
                  flex: 2,
                  child: TextField(
                    key: ValueKey('estimate-price-$i'),
                    controller: _items[i].price,
                    keyboardType: TextInputType.number,
                    onChanged: (_) => setState(() {}),
                    decoration: InputDecoration(
                        labelText: s.t('Цена, ₸', 'Бағасы, ₸', 'Price, ₸')),
                  ),
                ),
              ]),
            if (_items.length < 20)
              TextButton.icon(
                key: const ValueKey('estimate-add-item'),
                onPressed: () => setState(() => _items.add(_ItemDraft())),
                icon: const Icon(Icons.add),
                label:
                    Text(s.t('Добавить позицию', 'Позиция қосу', 'Add item')),
              ),
            Text(s.t(
                'Итоговую сумму считает сервер. Цена изменится только после согласия клиента.',
                'Жалпы соманы сервер есептейді. Баға тек клиент келіскеннен кейін өзгереді.',
                'The server computes the total. The price changes only after the customer approves.')),
            if (_failed)
              Text(
                s.t(
                    'Не удалось отправить. Дождитесь решения клиента по текущему предложению.',
                    'Жіберілмеді. Қазіргі ұсыныс бойынша клиент шешімін күтіңіз.',
                    'Could not send. Wait for the customer to decide on the current proposal.'),
                style: TextStyle(color: Theme.of(context).colorScheme.error),
              ),
            SizedBox(
              width: double.infinity,
              child: FilledButton(
                key: const ValueKey('estimate-submit'),
                onPressed: _busy || !_valid ? null : _submit,
                child: Text(s.t('Отправить клиенту', 'Клиентке жіберу',
                    'Send to customer')),
              ),
            ),
          ],
        ),
      ),
    );
  }
}
