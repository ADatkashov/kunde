import 'package:flutter/material.dart';
import 'package:kunde_api/home_service_cases_api.dart';

import 'home_service_photo_panel.dart';
import 'ride_strings.dart';

class HomeServiceCasesPanel extends StatefulWidget {
  const HomeServiceCasesPanel({
    required this.api,
    required this.path,
    this.customer = false,
    this.warrantyAvailable = false,
    this.admin = false,
    super.key,
  });

  final HomeServiceCasesApi api;
  final String path;
  final bool customer;
  final bool warrantyAvailable;
  final bool admin;

  @override
  State<HomeServiceCasesPanel> createState() => _HomeServiceCasesPanelState();
}

class _HomeServiceCasesPanelState extends State<HomeServiceCasesPanel> {
  late final _available = widget.api.available().onError((_, __) => false);
  Future<List<Map<String, dynamic>>>? _items;

  void _reload() {
    final result = widget.api.list(widget.path);
    setState(() {
      _items = result;
    });
  }

  Future<void> _open(Map<String, dynamic> item) async {
    await showModalBottomSheet<void>(
      context: context,
      isScrollControlled: true,
      showDragHandle: true,
      builder: (_) => _CaseDetail(
        api: widget.api,
        path: '${widget.path}/${item['id']}',
        customer: widget.customer,
        admin: widget.admin,
      ),
    );
    if (mounted) _reload();
  }

  Future<void> _newCase() async {
    final changed = await showModalBottomSheet<bool>(
      context: context,
      isScrollControlled: true,
      showDragHandle: true,
      builder: (_) => _NewCase(
        api: widget.api,
        path: widget.path,
        warrantyAvailable: widget.warrantyAvailable,
      ),
    );
    if (changed == true && mounted) _reload();
  }

  @override
  Widget build(BuildContext context) {
    final s = RideStrings(context);
    return FutureBuilder<bool>(
      future: _available,
      builder: (context, capability) {
        if (capability.data != true) return const SizedBox.shrink();
        return ExpansionTile(
          leading: const Icon(Icons.support_agent_outlined),
          title: Text(
            s.t(
              'Обращения по заказу',
              'Тапсырыс бойынша өтініштер',
              'Order cases',
            ),
          ),
          onExpansionChanged: (open) {
            if (open && _items == null) _reload();
          },
          children: [
            FutureBuilder<List<Map<String, dynamic>>>(
              future: _items,
              builder: (context, snapshot) {
                if (snapshot.hasError) {
                  return TextButton(onPressed: _reload, child: Text(s.retry));
                }
                if (!snapshot.hasData) return const LinearProgressIndicator();
                final items = snapshot.data!;
                if (items.isEmpty) {
                  return Padding(
                    padding: const EdgeInsets.all(12),
                    child: Text(
                      s.t(
                        'Обращений пока нет',
                        'Өтініштер әзірге жоқ',
                        'No cases yet',
                      ),
                    ),
                  );
                }
                return Column(
                  children: [
                    for (final summary in items)
                      Builder(builder: (context) {
                        final item =
                            (summary['item'] as Map).cast<String, dynamic>();
                        final unread = summary['unread'] == true;
                        return ListTile(
                          key: ValueKey('case-${item['id']}'),
                          leading: unread
                              ? Icon(Icons.mark_chat_unread_outlined,
                                  semanticLabel: s.t('Новые события',
                                      'Жаңа оқиғалар', 'New activity'))
                              : null,
                          title: Text(homeServiceCaseKindLabel(
                              s, item['kind'] as String)),
                          subtitle:
                              Text(_caseStatus(s, item['status'] as String)),
                          trailing: const Icon(Icons.chevron_right),
                          onTap: () => _open(item),
                        );
                      }),
                  ],
                );
              },
            ),
            if (widget.customer)
              TextButton.icon(
                onPressed: _newCase,
                icon: const Icon(Icons.add_comment_outlined),
                label: Text(s.t('Новое обращение', 'Жаңа өтініш', 'New case')),
              ),
          ],
        );
      },
    );
  }
}

String homeServiceCaseKindLabel(RideStrings s, String kind) =>
    kind == 'WARRANTY'
        ? s.t('Гарантийное обращение', 'Кепілдік өтініші', 'Warranty claim')
        : s.t('Жалоба', 'Шағым', 'Complaint');

String homeServiceCaseReasonLabel(RideStrings s, String reason) =>
    switch (reason) {
      'SERVICE_NOT_DELIVERED' => s.t(
          'Услуга не оказана',
          'Қызмет көрсетілмеді',
          'Service was not delivered',
        ),
      'QUALITY' => s.t('Качество работы', 'Жұмыс сапасы', 'Quality of work'),
      'DAMAGE' => s.t('Повреждение', 'Зақым', 'Damage'),
      'CONDUCT' => s.t('Поведение', 'Мінез-құлық', 'Conduct'),
      'NO_SHOW' =>
        s.t('Мастер не пришёл', 'Шебер келмеді', 'The master did not come'),
      'INCOMPLETE_WORK' => s.t(
          'Работа не завершена',
          'Жұмыс аяқталмады',
          'The work is incomplete',
        ),
      'UNAGREED_EXTRA_COST' => s.t(
          'Доплата без согласия',
          'Келісімсіз қосымша төлем',
          'Extra cost without agreement',
        ),
      'DEFECT_RETURNED' => s.t(
          'Проблема повторилась',
          'Мәселе қайталанды',
          'The defect returned',
        ),
      _ => s.t('Другое', 'Басқа', 'Other'),
    };

String _caseStatus(RideStrings s, String status) => switch (status) {
      'RESOLVED' => s.t('Рассмотрено', 'Қаралды', 'Resolved'),
      'ESCALATION_REQUESTED' => s.t(
          'Запрошена эскалация',
          'Жоғары деңгейде қарау сұралды',
          'Escalation requested',
        ),
      _ => s.t('Открыто', 'Ашық', 'Open'),
    };

String _role(RideStrings s, String role) => switch (role) {
      'EXECUTOR' => s.t('Мастер', 'Шебер', 'Master'),
      'PARTNER' => s.t('Партнёр', 'Серіктес', 'Partner'),
      'ADMIN' => s.t('Администратор', 'Әкімші', 'Administrator'),
      _ => s.t('Клиент', 'Клиент', 'Customer'),
    };

String _event(RideStrings s, String event) => switch (event) {
      'CREATED' => s.t('Обращение открыто', 'Өтініш ашылды', 'Case opened'),
      'REPLIED' => s.t('Добавлен ответ', 'Жауап қосылды', 'Reply added'),
      'RESOLVED' =>
        s.t('Сохранено решение', 'Шешім сақталды', 'Decision recorded'),
      _ => s.t(
          'Запрошена эскалация',
          'Жоғары деңгейде қарау сұралды',
          'Escalation requested',
        ),
    };

class _NewCase extends StatefulWidget {
  const _NewCase({
    required this.api,
    required this.path,
    required this.warrantyAvailable,
  });

  final HomeServiceCasesApi api;
  final String path;
  final bool warrantyAvailable;

  @override
  State<_NewCase> createState() => _NewCaseState();
}

class _NewCaseState extends State<_NewCase> {
  final _form = GlobalKey<FormState>();
  final _message = TextEditingController();
  String _type = 'COMPLAINT';
  String _reasonCode = 'QUALITY';
  String? _key;
  String? _payload;
  bool _busy = false;
  bool _failed = false;

  @override
  void dispose() {
    _message.dispose();
    super.dispose();
  }

  Future<void> _send() async {
    if (_busy || !_form.currentState!.validate()) return;
    final fields = {
      'kind': _type,
      'reason': _reasonCode,
      'description': _message.text.trim(),
    };
    final payload = fields.toString();
    if (_payload != payload) {
      _payload = payload;
      _key = widget.api.newKey();
    }
    setState(() {
      _busy = true;
      _failed = false;
    });
    try {
      await widget.api.create(widget.path, fields, _key!);
      if (mounted) Navigator.pop(context, true);
    } on Object {
      if (mounted)
        setState(() {
          _busy = false;
          _failed = true;
        });
    }
  }

  @override
  Widget build(BuildContext context) {
    final s = RideStrings(context);
    final reasons = _type == 'WARRANTY'
        ? const ['DEFECT_RETURNED']
        : const [
            'QUALITY',
            'INCOMPLETE_WORK',
            'UNAGREED_EXTRA_COST',
            'NO_SHOW',
            'SERVICE_NOT_DELIVERED',
            'DAMAGE',
            'CONDUCT',
            'OTHER',
          ];
    return _CaseSheet(
      child: Form(
        key: _form,
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.stretch,
          children: [
            Text(
              s.t('Новое обращение', 'Жаңа өтініш', 'New case'),
              style: Theme.of(context).textTheme.titleLarge,
            ),
            if (widget.warrantyAvailable)
              DropdownButtonFormField<String>(
                initialValue: _type,
                items: [
                  for (final kind in ['COMPLAINT', 'WARRANTY'])
                    DropdownMenuItem(
                        value: kind,
                        child: Text(homeServiceCaseKindLabel(s, kind))),
                ],
                onChanged: _busy
                    ? null
                    : (type) => setState(() {
                          _type = type!;
                          _reasonCode = type == 'WARRANTY'
                              ? 'DEFECT_RETURNED'
                              : 'QUALITY';
                        }),
              ),
            const SizedBox(height: 12),
            DropdownButtonFormField<String>(
              key: ValueKey(_type),
              initialValue: _reasonCode,
              decoration: InputDecoration(
                labelText: s.t('Причина', 'Себебі', 'Reason'),
              ),
              isExpanded: true,
              items: [
                for (final reason in reasons)
                  DropdownMenuItem(
                    value: reason,
                    child: Text(homeServiceCaseReasonLabel(s, reason)),
                  ),
              ],
              onChanged: _busy
                  ? null
                  : (reason) => setState(() => _reasonCode = reason!),
            ),
            const SizedBox(height: 12),
            TextFormField(
              controller: _message,
              enabled: !_busy,
              minLines: 3,
              maxLines: 6,
              maxLength: 2000,
              decoration: InputDecoration(
                labelText: s.t(
                  'Описание проблемы',
                  'Мәселенің сипаттамасы',
                  'Describe the issue',
                ),
              ),
              validator: (value) => value == null || value.trim().isEmpty
                  ? s.t(
                      'Опишите проблему',
                      'Мәселені сипаттаңыз',
                      'Describe the issue',
                    )
                  : null,
            ),
            if (_failed) Text(s.error),
            FilledButton(
              onPressed: _busy ? null : _send,
              child: Text(s.t('Отправить', 'Жіберу', 'Send')),
            ),
          ],
        ),
      ),
    );
  }
}

class _CaseDetail extends StatefulWidget {
  const _CaseDetail({
    required this.api,
    required this.path,
    required this.customer,
    required this.admin,
  });

  final HomeServiceCasesApi api;
  final String path;
  final bool customer;
  final bool admin;

  @override
  State<_CaseDetail> createState() => _CaseDetailState();
}

class _CaseDetailState extends State<_CaseDetail> {
  late Future<Map<String, dynamic>> _detail = widget.api.detail(widget.path);
  final _text = TextEditingController();
  String? _lastReply;
  String? _replyKey;
  String? _decision;
  int _version = 0;
  bool _busy = false;
  bool _failed = false;

  @override
  void dispose() {
    _text.dispose();
    super.dispose();
  }

  void _reload() {
    final detail = widget.api.detail(widget.path);
    setState(() {
      _detail = detail;
    });
  }

  Future<void> _send() async {
    final text = _text.text.trim();
    if (_busy || text.isEmpty) return;
    setState(() {
      _busy = true;
      _failed = false;
    });
    try {
      final decision = _decision;
      if (decision == null) {
        if (_lastReply != text) {
          _lastReply = text;
          _replyKey = widget.api.newKey();
        }
        await widget.api.reply(widget.path, text, _replyKey!);
        _lastReply = null;
        _replyKey = null;
      } else {
        await widget.api.decide(widget.path, decision, text, _version);
      }
      if (!mounted) return;
      _text.clear();
      _decision = null;
      _reload();
    } on Object {
      if (mounted) setState(() => _failed = true);
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  @override
  Widget build(BuildContext context) {
    final s = RideStrings(context);
    final theme = Theme.of(context);
    return _CaseSheet(
      child: FutureBuilder<Map<String, dynamic>>(
        future: _detail,
        builder: (context, snapshot) {
          if (snapshot.hasError) {
            return TextButton(onPressed: _reload, child: Text(s.retry));
          }
          if (!snapshot.hasData) return const LinearProgressIndicator();
          final data = snapshot.data!;
          final item = data['item'] as Map;
          _version = (item['version'] as num?)?.toInt() ?? 0;
          final closed = item['status'] == 'RESOLVED';
          final replies = (data['messages'] as List).cast<Map>();
          final history = (data['history'] as List).cast<Map>();
          return Column(
            crossAxisAlignment: CrossAxisAlignment.stretch,
            children: [
              Text(
                homeServiceCaseKindLabel(s, item['kind'] as String),
                style: theme.textTheme.titleLarge,
              ),
              Text(_caseStatus(s, item['status'] as String)),
              const SizedBox(height: 12),
              Text(
                homeServiceCaseReasonLabel(s, item['reason'] as String),
                style: theme.textTheme.titleSmall,
              ),
              Text(item['description'] as String),
              HomeServicePhotoPanel(
                api: widget.api.photos,
                path: '${widget.path}/photos',
                purposes:
                    widget.customer && !closed ? const {'EVIDENCE'} : const {},
              ),
              for (final reply in replies)
                ListTile(
                  contentPadding: EdgeInsets.zero,
                  title: Text(_role(s, reply['role'] as String)),
                  subtitle: Text(reply['message'] as String),
                ),
              ExpansionTile(
                title: Text(s.t('История', 'Тарих', 'History')),
                children: [
                  for (final event in history)
                    ListTile(
                      title: Text(_event(s, event['eventType'] as String)),
                      subtitle: Text(
                        [
                          if (event['actorRole'] case final String role)
                            _role(s, role),
                          _eventTime(context, event['occurredAt'] as String),
                        ].join(' · '),
                      ),
                    ),
                ],
              ),
              if (closed) ...[
                const Divider(),
                Text(
                  _decisionLabel(s, item['decision'] as String),
                  style: theme.textTheme.titleSmall,
                ),
                Text(item['decisionNote'] as String),
              ] else ...[
                if (widget.admin)
                  Wrap(
                    spacing: 8,
                    children: [
                      ChoiceChip(
                        selected: _decision == null,
                        onSelected: _busy
                            ? null
                            : (_) => setState(() => _decision = null),
                        label: Text(s.t('Ответить', 'Жауап беру', 'Reply')),
                      ),
                      for (final decision in _decisions)
                        ChoiceChip(
                          key: ValueKey('case-decision-$decision'),
                          selected: _decision == decision,
                          onSelected: _busy
                              ? null
                              : (_) => setState(() => _decision = decision),
                          label: Text(_decisionLabel(s, decision)),
                        ),
                    ],
                  ),
                TextField(
                  controller: _text,
                  enabled: !_busy,
                  maxLength: 2000,
                  minLines: 2,
                  maxLines: 5,
                  onChanged: (_) => setState(() {}),
                  decoration: InputDecoration(
                    labelText: _decision == null
                        ? s.t('Ответ', 'Жауап', 'Reply')
                        : s.t(
                            'Обоснование решения',
                            'Шешімнің негіздемесі',
                            'Decision note',
                          ),
                  ),
                ),
                if (_failed) Text(s.error),
                FilledButton(
                  onPressed: _busy || _text.text.trim().isEmpty ? null : _send,
                  child: Text(
                    _decision == null
                        ? s.t('Отправить ответ', 'Жауап жіберу', 'Send reply')
                        : s.t(
                            'Сохранить решение',
                            'Шешімді сақтау',
                            'Save decision',
                          ),
                  ),
                ),
              ],
            ],
          );
        },
      ),
    );
  }
}

const _decisions = ['UPHELD', 'DISMISSED', 'PARTIAL', 'NO_ACTION'];

String _decisionLabel(RideStrings s, String decision) => switch (decision) {
      'UPHELD' => s.t(
          'В пользу клиента',
          'Клиент пайдасына',
          'In favour of the customer',
        ),
      'DISMISSED' => s.t(
          'В пользу партнёра',
          'Серіктес пайдасына',
          'In favour of the partner',
        ),
      'PARTIAL' =>
        s.t('Частичное решение', 'Ішінара шешім', 'Partial decision'),
      _ => s.t('Без действий', 'Әрекетсіз', 'No action'),
    };

String _eventTime(BuildContext context, String iso) {
  final value = DateTime.tryParse(iso)?.toLocal();
  if (value == null) return '';
  final locale = MaterialLocalizations.of(context);
  return '${locale.formatMediumDate(value)}, ${locale.formatTimeOfDay(TimeOfDay.fromDateTime(value))}';
}

class _CaseSheet extends StatelessWidget {
  const _CaseSheet({required this.child});

  final Widget child;

  @override
  Widget build(BuildContext context) => SafeArea(
        child: ConstrainedBox(
          constraints: BoxConstraints(
            maxHeight: MediaQuery.sizeOf(context).height * .8,
          ),
          child: SingleChildScrollView(
            padding: EdgeInsets.fromLTRB(
              20,
              0,
              20,
              16 + MediaQuery.viewInsetsOf(context).bottom,
            ),
            child: child,
          ),
        ),
      );
}
