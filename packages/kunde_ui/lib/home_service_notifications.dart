import 'package:flutter/material.dart';

import 'home_service_dispute_panel.dart' show DisputeRequest;
import 'ride_strings.dart';

/// Wording of a notification kind. The server stores only the kind, so every language is worded here.
String homeServiceNotificationText(RideStrings s, String kind) =>
    switch (kind) {
      'DISPUTE_OPENED' => s.t('Открыто обращение по заказу',
          'Тапсырыс бойынша өтініш ашылды', 'A dispute was opened'),
      'DISPUTE_REPLIED' => s.t('Новый ответ по обращению',
          'Өтініш бойынша жаңа жауап', 'New reply on a dispute'),
      'DISPUTE_RESOLVED' =>
        s.t('Обращение рассмотрено', 'Өтініш қаралды', 'A dispute was decided'),
      'ESTIMATE_PROPOSED' => s.t('Мастер предложил смету', 'Шебер смета ұсынды',
          'The master proposed an estimate'),
      'ESTIMATE_ACCEPTED' => s.t(
          'Смета согласована', 'Смета келісілді', 'The estimate was approved'),
      'ESTIMATE_REJECTED' => s.t(
          'Смета отклонена', 'Смета қабылданбады', 'The estimate was declined'),
      'ESTIMATE_WITHDRAWN' => s.t('Мастер отозвал смету',
          'Шебер сметаны қайтарып алды', 'The master withdrew the estimate'),
      'VISIT_EN_ROUTE' =>
        s.t('Мастер выехал', 'Шебер жолға шықты', 'The master is on the way'),
      'VISIT_ARRIVED' =>
        s.t('Мастер прибыл', 'Шебер келді', 'The master has arrived'),
      'WORK_STARTED' =>
        s.t('Работа началась', 'Жұмыс басталды', 'Work has started'),
      'ORDER_COMPLETED' =>
        s.t('Заказ выполнен', 'Тапсырыс орындалды', 'The order is done'),
      'ASSIGNMENT_DECLINED' => s.t('Мастер отказался от заказа',
          'Шебер тапсырыстан бас тартты', 'The master declined the order'),
      _ => s.t('Новое событие', 'Жаңа оқиға', 'New event'),
    };

/// A bell with the unread count; opens the list. [path] is the role's notifications endpoint.
class HomeServiceNotificationsButton extends StatefulWidget {
  const HomeServiceNotificationsButton({
    required this.request,
    required this.path,
    this.onOpenOrder,
    super.key,
  });

  final DisputeRequest request;
  final String path;

  /// Called with the order ID when a notification is tapped; the list closes first.
  final void Function(String bookingId)? onOpenOrder;

  @override
  State<HomeServiceNotificationsButton> createState() =>
      _HomeServiceNotificationsButtonState();
}

class _HomeServiceNotificationsButtonState
    extends State<HomeServiceNotificationsButton> {
  int _unread = 0;

  @override
  void initState() {
    super.initState();
    _refresh();
  }

  Future<void> _refresh() async {
    try {
      final page = await widget.request('GET', '${widget.path}?limit=1')
          as Map<String, dynamic>;
      if (mounted) setState(() => _unread = (page['unread'] as num).toInt());
    } catch (_) {
      // The bell stays quiet when notifications cannot be loaded.
    }
  }

  @override
  Widget build(BuildContext context) {
    final s = RideStrings(context);
    return IconButton(
      key: const ValueKey('notifications-bell'),
      tooltip: s.t('Уведомления', 'Хабарландырулар', 'Notifications'),
      icon: Badge(
        isLabelVisible: _unread > 0,
        label: Text(_unread > 99 ? '99+' : '$_unread'),
        child: const Icon(Icons.notifications_outlined),
      ),
      onPressed: () async {
        await Navigator.of(context).push<void>(MaterialPageRoute(
          builder: (_) => HomeServiceNotificationsScreen(
            request: widget.request,
            path: widget.path,
            onOpenOrder: widget.onOpenOrder,
          ),
        ));
        if (mounted) await _refresh();
      },
    );
  }
}

class HomeServiceNotificationsScreen extends StatefulWidget {
  const HomeServiceNotificationsScreen({
    required this.request,
    required this.path,
    this.onOpenOrder,
    super.key,
  });

  final DisputeRequest request;
  final String path;
  final void Function(String bookingId)? onOpenOrder;

  @override
  State<HomeServiceNotificationsScreen> createState() =>
      _HomeServiceNotificationsScreenState();
}

class _HomeServiceNotificationsScreenState
    extends State<HomeServiceNotificationsScreen> {
  List<Map<String, dynamic>> _items = const [];
  bool _loading = true;
  bool _failed = false;

  @override
  void initState() {
    super.initState();
    _load();
  }

  Future<void> _load() async {
    setState(() {
      _loading = true;
      _failed = false;
    });
    try {
      final page = await widget.request('GET', '${widget.path}?limit=50')
          as Map<String, dynamic>;
      if (mounted) {
        setState(() {
          _items = (page['items'] as List).cast<Map<String, dynamic>>();
        });
      }
    } catch (_) {
      if (mounted) setState(() => _failed = true);
    } finally {
      if (mounted) setState(() => _loading = false);
    }
  }

  Future<void> _readAll() async {
    try {
      await widget
          .request('POST', '${widget.path}/read-all', expected: const {204});
    } catch (_) {
      // Reloading shows the real state.
    }
    await _load();
  }

  Future<void> _open(Map<String, dynamic> item) async {
    if (item['read'] != true) {
      try {
        await widget.request('POST', '${widget.path}/${item['id']}/read',
            expected: const {204});
        if (mounted) {
          setState(() {
            _items = [
              for (final i in _items)
                if (i['id'] == item['id']) {...i, 'read': true} else i,
            ];
          });
        }
      } catch (_) {
        // Opening the order matters more than the read mark.
      }
    }
    final open = widget.onOpenOrder;
    if (open != null && mounted) {
      Navigator.of(context).pop();
      open(item['bookingId'] as String);
    }
  }

  @override
  Widget build(BuildContext context) {
    final s = RideStrings(context);
    final theme = Theme.of(context);
    return Scaffold(
      appBar: AppBar(
        title: Text(s.t('Уведомления', 'Хабарландырулар', 'Notifications')),
        actions: [
          TextButton(
            key: const ValueKey('notifications-read-all'),
            onPressed: _items.any((i) => i['read'] != true) ? _readAll : null,
            child: Text(s.t('Прочитать всё', 'Бәрін оқу', 'Mark all read')),
          ),
        ],
      ),
      body: _loading
          ? const Center(child: CircularProgressIndicator())
          : _failed
              ? Center(
                  child: Column(mainAxisSize: MainAxisSize.min, children: [
                    Text(s.t('Не удалось загрузить', 'Жүктелмеді',
                        'Could not load')),
                    TextButton(
                      key: const ValueKey('notifications-retry'),
                      onPressed: _load,
                      child: Text(s.t('Повторить', 'Қайталау', 'Retry')),
                    ),
                  ]),
                )
              : _items.isEmpty
                  ? Center(
                      child: Text(s.t('Уведомлений нет', 'Хабарландыру жоқ',
                          'No notifications')),
                    )
                  : RefreshIndicator(
                      onRefresh: _load,
                      child: ListView.separated(
                        itemCount: _items.length,
                        separatorBuilder: (_, __) => const Divider(height: 1),
                        itemBuilder: (context, index) {
                          final item = _items[index];
                          final unread = item['read'] != true;
                          return ListTile(
                            key: ValueKey('notification-${item['id']}'),
                            leading: Icon(
                              unread
                                  ? Icons.notifications_active
                                  : Icons.notifications_none,
                              color: unread ? theme.colorScheme.primary : null,
                            ),
                            title: Text(
                              homeServiceNotificationText(
                                  s, item['kind'] as String),
                              style: unread
                                  ? const TextStyle(fontWeight: FontWeight.w700)
                                  : null,
                            ),
                            subtitle:
                                Text('${item['createdAt']}'.split('T').first),
                            onTap: () => _open(item),
                          );
                        },
                      ),
                    ),
    );
  }
}
