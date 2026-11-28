import 'package:flutter/material.dart';
import 'package:kunde_auth/auth_repository.dart';
import 'package:kunde_localization/kunde_formats.dart';
import 'package:kunde_ui/ride_strings.dart';

/// Real KPIs of Home Services from the server (platform-wide `HOME_SERVICES_OPERATIONS`). Nothing is computed or invented here:
/// a missing value is shown as a dash, and platform revenue is not shown because there is no verified financial data.
class HomeServicesDashboardScreen extends StatefulWidget {
  const HomeServicesDashboardScreen({required this.auth, super.key});

  final AuthRepository auth;

  @override
  State<HomeServicesDashboardScreen> createState() =>
      _HomeServicesDashboardScreenState();
}

class _HomeServicesDashboardScreenState
    extends State<HomeServicesDashboardScreen> {
  int _days = 30;
  late Future<Map<String, dynamic>> _data = _load();

  Future<Map<String, dynamic>> _load() async {
    final now = DateTime.now();
    String date(DateTime d) =>
        '${d.year.toString().padLeft(4, '0')}-${d.month.toString().padLeft(2, '0')}-${d.day.toString().padLeft(2, '0')}';
    final from = now.subtract(Duration(days: _days - 1));
    final data = await widget.auth.authorizedJson(
      'GET',
      'admin/home-services/dashboard?from=${date(from)}&to=${date(now)}',
    );
    return data as Map<String, dynamic>;
  }

  void _reload() {
    final next = _load();
    setState(() {
      _data = next;
    });
  }

  @override
  Widget build(BuildContext context) {
    final s = RideStrings(context);
    return Scaffold(
      appBar: AppBar(
        title: Text(s.t('Дом и быт: обзор', 'Үй және тұрмыс: шолу',
            'Home services overview')),
      ),
      body: FutureBuilder<Map<String, dynamic>>(
        future: _data,
        builder: (context, snapshot) {
          if (snapshot.connectionState != ConnectionState.done) {
            return const Center(child: CircularProgressIndicator());
          }
          if (snapshot.hasError) {
            return Center(
              child: Column(
                mainAxisSize: MainAxisSize.min,
                children: [
                  Text(s.t(
                      'Не удалось загрузить', 'Жүктелмеді', 'Could not load')),
                  TextButton(
                    key: const ValueKey('dashboard-retry'),
                    onPressed: _reload,
                    child: Text(s.t('Повторить', 'Қайталау', 'Retry')),
                  ),
                ],
              ),
            );
          }
          return _body(context, s, snapshot.data!);
        },
      ),
    );
  }

  Widget _body(BuildContext context, RideStrings s, Map<String, dynamic> d) {
    final theme = Theme.of(context);
    final kpi = d['kpi'] as Map<String, dynamic>;
    final locale = Localizations.localeOf(context);
    String money(num? minor) =>
        minor == null ? '—' : KundeFormats.money(minor.toInt(), 'KZT', locale);
    String number(num? value, [int digits = 0]) =>
        value == null ? '—' : value.toStringAsFixed(digits);
    final days = (d['days'] as List).cast<Map<String, dynamic>>();
    final services = (d['services'] as List).cast<Map<String, dynamic>>();
    final recent = (d['recent'] as List).cast<Map<String, dynamic>>();
    final problems = (d['problems'] as List).cast<Map<String, dynamic>>();
    final cards = <(String, String, IconData)>[
      (
        s.t('Партнёры', 'Серіктестер', 'Partners'),
        number(kpi['partners'] as num),
        Icons.storefront_outlined
      ),
      (
        s.t('Мастера', 'Шеберлер', 'Masters'),
        number(kpi['masters'] as num),
        Icons.engineering_outlined
      ),
      (
        s.t('Новые заказы', 'Жаңа тапсырыстар', 'New orders'),
        number(kpi['newOrders'] as num),
        Icons.fiber_new_outlined
      ),
      (
        s.t('Активные', 'Белсенді', 'Active'),
        number(kpi['activeOrders'] as num),
        Icons.bolt_outlined
      ),
      (
        s.t('Завершённые', 'Аяқталған', 'Completed'),
        number(kpi['completedOrders'] as num),
        Icons.task_alt_outlined
      ),
      (
        s.t('Отменённые', 'Бас тартылған', 'Cancelled'),
        number(kpi['cancelledOrders'] as num),
        Icons.cancel_outlined
      ),
      (
        s.t('Средний чек', 'Орташа чек', 'Average check'),
        money(kpi['averageCheckMinor'] as num?),
        Icons.receipt_long_outlined
      ),
      (
        s.t('Рейтинг', 'Рейтинг', 'Rating'),
        kpi['averageRating'] == null
            ? '—'
            : '${number(kpi['averageRating'] as num, 1)} (${kpi['ratingCount']})',
        Icons.star_outline_rounded
      ),
      (
        s.t('Споры', 'Дауlар', 'Disputes'),
        '${kpi['openDisputes']} / ${kpi['disputesInPeriod']}',
        Icons.report_problem_outlined
      ),
      (
        s.t('Назначение, мин', 'Тағайындау, мин', 'Assignment, min'),
        number(kpi['averageAssignMinutes'] as num?, 1),
        Icons.assignment_ind_outlined
      ),
      (
        s.t('Прибытие, мин', 'Келу, мин', 'Arrival, min'),
        number(kpi['averageArrivalMinutes'] as num?, 1),
        Icons.directions_car_outlined
      ),
    ];
    return RefreshIndicator(
      onRefresh: () async => _reload(),
      child: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          Wrap(spacing: 8, children: [
            for (final days in const [7, 30, 90])
              ChoiceChip(
                key: ValueKey('period-$days'),
                label: Text(s.t('$days дн.', '$days күн', '$days days')),
                selected: _days == days,
                onSelected: (_) {
                  _days = days;
                  _reload();
                },
              ),
          ]),
          const SizedBox(height: 12),
          Container(
            key: const ValueKey('dashboard-gmv'),
            padding: const EdgeInsets.all(20),
            decoration: BoxDecoration(
              borderRadius: BorderRadius.circular(24),
              gradient: LinearGradient(
                colors: [
                  theme.colorScheme.primary,
                  theme.colorScheme.tertiary,
                ],
              ),
            ),
            child: Column(
              crossAxisAlignment: CrossAxisAlignment.start,
              children: [
                Text('GMV',
                    style: theme.textTheme.labelLarge
                        ?.copyWith(color: theme.colorScheme.onPrimary)),
                Text(
                  money(kpi['gmvMinor'] as num),
                  style: theme.textTheme.headlineMedium?.copyWith(
                      color: theme.colorScheme.onPrimary,
                      fontWeight: FontWeight.w700),
                ),
                Text(
                  s.t(
                      'Завершённые заказы с согласованными доп. работами. Выручка платформы не показывается: нет подтверждённых финансовых данных.',
                      'Келісілген қосымша жұмыстармен аяқталған тапсырыстар. Платформа табысы көрсетілмейді: расталған қаржы деректері жоқ.',
                      'Completed orders with approved extra work. Platform revenue is not shown: there is no verified financial data.'),
                  style: theme.textTheme.bodySmall
                      ?.copyWith(color: theme.colorScheme.onPrimary),
                ),
              ],
            ),
          ),
          const SizedBox(height: 12),
          Wrap(
            spacing: 12,
            runSpacing: 12,
            children: [
              for (final (label, value, icon) in cards)
                SizedBox(
                  width: 160,
                  child: Card(
                    child: Padding(
                      padding: const EdgeInsets.all(12),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Icon(icon, color: theme.colorScheme.primary),
                          const SizedBox(height: 8),
                          Text(value,
                              key: ValueKey('kpi-$label'),
                              style: theme.textTheme.titleLarge),
                          Text(label, style: theme.textTheme.bodySmall),
                        ],
                      ),
                    ),
                  ),
                ),
            ],
          ),
          const SizedBox(height: 16),
          Text(
              s.t('Заказы по дням', 'Күндер бойынша тапсырыстар',
                  'Orders by day'),
              style: theme.textTheme.titleMedium),
          SizedBox(
            height: 160,
            child: days.isEmpty
                ? Center(child: Text(s.t('Нет данных', 'Дерек жоқ', 'No data')))
                : CustomPaint(
                    key: const ValueKey('orders-chart'),
                    painter: _LinePainter(
                      created: [
                        for (final x in days) (x['created'] as num).toDouble()
                      ],
                      cancelled: [
                        for (final x in days) (x['cancelled'] as num).toDouble()
                      ],
                      line: theme.colorScheme.primary,
                      muted: theme.colorScheme.error,
                      grid: theme.colorScheme.outlineVariant,
                    ),
                    size: Size.infinite,
                  ),
          ),
          Row(children: [
            _legend(theme.colorScheme.primary,
                s.t('Созданные', 'Құрылған', 'Created')),
            const SizedBox(width: 16),
            _legend(theme.colorScheme.error,
                s.t('Отменённые', 'Бас тартылған', 'Cancelled')),
          ]),
          const SizedBox(height: 16),
          Text(s.t('Услуги', 'Қызметтер', 'Services'),
              style: theme.textTheme.titleMedium),
          for (final x in services)
            _bar(theme, '${x['name']}', (x['orders'] as num).toInt(),
                (services.first['orders'] as num).toInt()),
          if (services.isEmpty) Text(s.t('Нет данных', 'Дерек жоқ', 'No data')),
          const SizedBox(height: 16),
          Text(
              s.t('Проблемные заказы', 'Мәселелі тапсырыстар',
                  'Problem orders'),
              style: theme.textTheme.titleMedium),
          for (final p in problems)
            ListTile(
              key: ValueKey('problem-${p['bookingId']}'),
              dense: true,
              leading: const Icon(Icons.warning_amber_rounded),
              title: Text('${p['bookingNumber']}'),
              subtitle: Text(p['reason'] == 'OPEN_DISPUTE'
                  ? s.t('Открытый спор', 'Ашық дау', 'Open dispute')
                  : s.t(
                      'Скоро начало, мастер не назначен',
                      'Жақында басталады, шебер тағайындалмаған',
                      'Starts soon, no master')),
            ),
          if (problems.isEmpty) Text(s.t('Нет', 'Жоқ', 'None')),
          const SizedBox(height: 16),
          Text(s.t('Последние заказы', 'Соңғы тапсырыстар', 'Recent orders'),
              style: theme.textTheme.titleMedium),
          for (final r in recent)
            ListTile(
              key: ValueKey('recent-${r['id']}'),
              dense: true,
              title: Text('${r['bookingNumber']} · ${r['serviceName']}'),
              subtitle: Text('${r['venueName']} · ${r['status']}'),
              trailing: Text(money(r['priceMinor'] as num)),
            ),
        ],
      ),
    );
  }

  Widget _legend(Color color, String label) => Row(children: [
        Container(width: 10, height: 10, color: color),
        const SizedBox(width: 4),
        Text(label),
      ]);

  Widget _bar(ThemeData theme, String name, int value, int max) => Padding(
        padding: const EdgeInsets.symmetric(vertical: 4),
        child: Row(children: [
          Expanded(flex: 3, child: Text(name, overflow: TextOverflow.ellipsis)),
          Expanded(
            flex: 4,
            child: ClipRRect(
              borderRadius: BorderRadius.circular(8),
              child: LinearProgressIndicator(
                value: max == 0 ? 0 : value / max,
                minHeight: 10,
              ),
            ),
          ),
          SizedBox(width: 36, child: Text('$value', textAlign: TextAlign.end)),
        ]),
      );
}

class _LinePainter extends CustomPainter {
  _LinePainter({
    required this.created,
    required this.cancelled,
    required this.line,
    required this.muted,
    required this.grid,
  });

  final List<double> created;
  final List<double> cancelled;
  final Color line;
  final Color muted;
  final Color grid;

  @override
  void paint(Canvas canvas, Size size) {
    final peak =
        [...created, ...cancelled, 1.0].reduce((a, b) => a > b ? a : b);
    final gridPaint = Paint()
      ..color = grid
      ..strokeWidth = 1;
    for (var i = 0; i <= 3; i++) {
      final y = size.height * i / 3;
      canvas.drawLine(Offset(0, y), Offset(size.width, y), gridPaint);
    }
    void draw(List<double> values, Color color) {
      final path = Path();
      for (var i = 0; i < values.length; i++) {
        final x = values.length == 1
            ? size.width / 2
            : size.width * i / (values.length - 1);
        final y = size.height - size.height * values[i] / peak;
        if (i == 0) {
          path.moveTo(x, y);
        } else {
          path.lineTo(x, y);
        }
        canvas.drawCircle(Offset(x, y), 3, Paint()..color = color);
      }
      canvas.drawPath(
        path,
        Paint()
          ..color = color
          ..style = PaintingStyle.stroke
          ..strokeWidth = 2,
      );
    }

    draw(created, line);
    draw(cancelled, muted);
  }

  @override
  bool shouldRepaint(_LinePainter old) =>
      old.created != created || old.cancelled != cancelled;
}
