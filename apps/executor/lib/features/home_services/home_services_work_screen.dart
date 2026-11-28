import 'package:kunde_api/home_service_cases_api.dart';
import 'package:kunde_ui/home_service_cases_panel.dart';
import 'package:kunde_api/home_service_photos_api.dart';
import 'package:kunde_ui/home_service_dispute_panel.dart';
import 'package:kunde_ui/home_service_estimate_panel.dart';
import 'package:kunde_ui/home_service_notifications.dart';
import 'package:kunde_ui/home_service_photo_panel.dart';

import 'package:flutter/material.dart';
import 'package:geolocator/geolocator.dart';

import 'package:kunde_auth/auth_repository.dart';
import 'package:kunde_ui/ride_strings.dart';

import 'home_service_case_orders_screen.dart';
import 'home_services_rating_screen.dart';

const _root = 'executor/home-services';

/// KUNDE Executor for a Home Services master: link by invite code, then walk each visit in order —
/// on the way (with an ETA), arrived, started, finished. The server enforces the order and who may do it.
class HomeServicesWorkScreen extends StatefulWidget {
  const HomeServicesWorkScreen(
      {required this.auth, this.readPosition, super.key});

  final AuthRepository auth;

  /// The master's position when leaving, so the server can measure the road ETA; injected in tests. A failure here only
  /// means the ETA typed by the master is used instead.
  final Future<({double latitude, double longitude})> Function()? readPosition;

  /// The one next action a job offers, from its booking [status] and visit [stage].
  static String? nextAction(String status, String? stage) =>
      switch ((status, stage)) {
        ('CONFIRMED', null) => 'EN_ROUTE',
        ('CONFIRMED', 'EN_ROUTE') => 'ARRIVED',
        ('CONFIRMED', 'ARRIVED') => 'START',
        ('IN_PROGRESS', _) => 'COMPLETE',
        _ => null,
      };

  @override
  State<HomeServicesWorkScreen> createState() => _HomeServicesWorkScreenState();
}

class _HomeServicesWorkScreenState extends State<HomeServicesWorkScreen> {
  late Future<List<Map<String, dynamic>>> _jobs = _load();
  late final _casesAvailable =
      HomeServiceCasesApi(widget.auth).available().onError((_, __) => false);
  final _code = TextEditingController();
  final _eta = TextEditingController(text: '20');
  bool _busy = false;
  String? _error;

  Future<List<Map<String, dynamic>>> _load() async =>
      ((await widget.auth.authorizedJson('GET', '$_root/jobs'))
              as List<dynamic>)
          .cast<Map<String, dynamic>>();

  void _reload() => setState(() {
        _jobs = _load();
      });

  @override
  void dispose() {
    _code.dispose();
    _eta.dispose();
    super.dispose();
  }

  Future<void> _run(Future<void> Function() action) async {
    final s = RideStrings(context);
    setState(() {
      _busy = true;
      _error = null;
    });
    try {
      await action();
      if (mounted) _reload();
    } on IdentityApiError catch (e) {
      _error = e.code == 'JOB_STATE_INVALID'
          ? s.t(
              'Действие сейчас недоступно: обновите список',
              'Әрекет қазір қолжетімсіз: тізімді жаңартыңыз',
              'Action not available now: refresh the list')
          : s.error;
      if (mounted) _reload();
    } on IdentityUnavailable {
      // No network or a timeout: the visit did not change, so say so and keep the screen as it is.
      _error = s.t(
          'Нет связи с сервером. Проверьте интернет и повторите.',
          'Сервермен байланыс жоқ. Интернетті тексеріп, қайталаңыз.',
          'No connection. Check the internet and try again.');
    } finally {
      if (mounted) setState(() => _busy = false);
    }
  }

  Future<({double latitude, double longitude})?> _position() async {
    try {
      if (widget.readPosition != null) return await widget.readPosition!();
      if (!await Geolocator.isLocationServiceEnabled()) return null;
      var permission = await Geolocator.checkPermission();
      if (permission == LocationPermission.denied) {
        permission = await Geolocator.requestPermission();
      }
      if (permission != LocationPermission.whileInUse &&
          permission != LocationPermission.always) {
        return null;
      }
      final p = await Geolocator.getCurrentPosition(
        locationSettings:
            const LocationSettings(timeLimit: Duration(seconds: 12)),
      );
      return (latitude: p.latitude, longitude: p.longitude);
    } catch (_) {
      return null;
    }
  }

  Future<void> _link() => _run(() async {
        await widget.auth.authorizedJson('POST', '$_root/link',
            body: {'code': _code.text.trim()}, expected: const {200, 204});
      });

  Future<void> _act(Map<String, dynamic> job, String action) => _run(() async {
        final id = job['id'];
        switch (action) {
          case 'EN_ROUTE':
            final here = await _position();
            await widget.auth
                .authorizedJson('PUT', '$_root/jobs/$id/stage', body: {
              'stage': 'EN_ROUTE',
              if (int.tryParse(_eta.text.trim()) != null)
                'etaMinutes': int.parse(_eta.text.trim()),
              if (here != null) 'latitude': here.latitude,
              if (here != null) 'longitude': here.longitude,
            });
          case 'ARRIVED':
            await widget.auth.authorizedJson('PUT', '$_root/jobs/$id/stage',
                body: {'stage': 'ARRIVED'});
          case 'START':
            await widget.auth.authorizedJson('POST', '$_root/jobs/$id/start');
          case 'COMPLETE':
            await widget.auth
                .authorizedJson('POST', '$_root/jobs/$id/complete');
        }
      });

  Future<void> _decline(Map<String, dynamic> job) async {
    final s = RideStrings(context);
    final form = GlobalKey<FormState>();
    var reason = '';
    final confirmed = await showDialog<bool>(
      context: context,
      builder: (context) => AlertDialog(
        title: Text(s.t('Отказаться от задания?',
            'Тапсырмадан бас тартасыз ба?', 'Decline this job?')),
        content: Form(
          key: form,
          child: TextFormField(
            autofocus: true,
            maxLength: 200,
            maxLines: 3,
            decoration: InputDecoration(
              labelText: s.t('Причина', 'Себеп', 'Reason'),
            ),
            onChanged: (value) => reason = value.trim(),
            validator: (_) => reason.isEmpty
                ? s.t('Укажите причину', 'Себебін көрсетіңіз', 'Enter a reason')
                : null,
          ),
        ),
        actions: [
          TextButton(
            onPressed: () => Navigator.pop(context, false),
            child: Text(s.back),
          ),
          FilledButton(
            onPressed: () {
              if (form.currentState!.validate()) Navigator.pop(context, true);
            },
            child: Text(s.t('Отказаться', 'Бас тарту', 'Decline')),
          ),
        ],
      ),
    );
    if (confirmed != true || !mounted) return;
    await _run(() async {
      await widget.auth.authorizedJson(
        'POST',
        '$_root/jobs/${job['id']}/decline',
        body: {'expectedVersion': job['version'], 'reason': reason},
        expected: const {204},
      );
    });
  }

  String _label(RideStrings s, String action) => switch (action) {
        'EN_ROUTE' => s.t('Выехал', 'Шықтым', 'On my way'),
        'ARRIVED' => s.t('Прибыл на место', 'Жеттім', 'Arrived'),
        'START' => s.t('Начать работу', 'Жұмысты бастау', 'Start work'),
        _ => s.t('Завершить', 'Аяқтау', 'Finish'),
      };

  @override
  Widget build(BuildContext context) {
    final s = RideStrings(context);
    return Scaffold(
      appBar: AppBar(
        title: Text(s.t('Дом и быт: мои заказы',
            'Үй және тұрмыс: тапсырыстарым', 'Home services: my jobs')),
        actions: [
          FutureBuilder<bool>(
            future: _casesAvailable,
            builder: (context, capability) {
              if (capability.data != true) return const SizedBox.shrink();
              return IconButton(
                tooltip: s.t(
                    'Обращения по выполненным заказам',
                    'Аяқталған тапсырыстар бойынша өтініштер',
                    'Completed job cases'),
                icon: const Icon(Icons.support_agent_outlined),
                onPressed: () => Navigator.of(context).push<void>(
                  MaterialPageRoute(
                    builder: (_) =>
                        HomeServiceCaseOrdersScreen(auth: widget.auth),
                  ),
                ),
              );
            },
          ),
          HomeServiceNotificationsButton(
            request: widget.auth.authorizedJson,
            path: 'home-services/notifications',
          ),
          IconButton(
            key: const ValueKey('open-rating'),
            tooltip: s.t('Мой рейтинг', 'Менің рейтингім', 'My rating'),
            icon: const Icon(Icons.star_outline_rounded),
            onPressed: () => Navigator.of(context).push<void>(
              MaterialPageRoute(
                builder: (_) => HomeServicesRatingScreen(auth: widget.auth),
              ),
            ),
          ),
        ],
      ),
      body: FutureBuilder<List<Map<String, dynamic>>>(
        future: _jobs,
        builder: (context, state) {
          if (state.connectionState != ConnectionState.done) {
            return const Center(child: CircularProgressIndicator());
          }
          final err = state.error;
          if (err is IdentityApiError && err.code == 'NOT_A_MASTER') {
            return _linkForm(s);
          }
          if (state.hasError) {
            return Center(
              child: Column(mainAxisSize: MainAxisSize.min, children: [
                Text(s.error),
                TextButton(onPressed: _reload, child: Text(s.retry)),
              ]),
            );
          }
          final jobs = state.data!;
          return RefreshIndicator(
            onRefresh: () async => _reload(),
            child: ListView(
              physics: const AlwaysScrollableScrollPhysics(),
              padding: const EdgeInsets.all(16),
              children: [
                if (_error != null)
                  Text(_error!,
                      style: TextStyle(
                          color: Theme.of(context).colorScheme.error)),
                if (jobs.isEmpty)
                  Text(s.t('Ближайших заказов нет', 'Таяу тапсырыстар жоқ',
                      'No upcoming jobs')),
                if (jobs.isNotEmpty)
                  TextField(
                    key: const ValueKey('eta'),
                    controller: _eta,
                    keyboardType: TextInputType.number,
                    decoration: InputDecoration(
                        labelText: s.t('Время в пути, мин', 'Жолда, мин',
                            'Travel time, min')),
                  ),
                for (final job in jobs)
                  Card(
                    child: Padding(
                      padding: const EdgeInsets.all(12),
                      child: Column(
                        crossAxisAlignment: CrossAxisAlignment.start,
                        children: [
                          Text('${job['serviceName']}',
                              style: Theme.of(context).textTheme.titleMedium),
                          Text('${job['addressText'] ?? ''}'),
                          Text('${job['startsAt']}'.replaceFirst('T', ' ')),
                          HomeServicePhotoPanel(
                            key: ValueKey('job-photos-${job['id']}'),
                            api: HomeServicePhotosApi(widget.auth),
                            path: '$_root/jobs/${job['id']}/photos',
                            executor: true,
                            purposes: job['status'] == 'IN_PROGRESS'
                                ? const {'AFTER', 'EXTRA'}
                                : job['stage'] == 'ARRIVED'
                                    ? const {'BEFORE'}
                                    : const {},
                          ),
                          HomeServiceCasesPanel(
                            key: ValueKey('job-cases-${job['id']}'),
                            api: HomeServiceCasesApi(widget.auth),
                            path: '$_root/jobs/${job['id']}/cases',
                          ),
                          HomeServiceDisputePanel(
                            key: ValueKey('job-disputes-${job['id']}'),
                            request: widget.auth.authorizedJson,
                            path: '$_root/jobs/${job['id']}/disputes',
                            canOpen: false,
                          ),
                          HomeServiceEstimatePanel(
                            key: ValueKey('job-estimates-${job['id']}'),
                            request: widget.auth.authorizedJson,
                            path: '$_root/jobs/${job['id']}/estimates',
                            role: EstimateRole.executor,
                            canPropose: job['status'] == 'IN_PROGRESS' ||
                                job['stage'] == 'ARRIVED',
                          ),
                          if (HomeServicesWorkScreen.nextAction(
                                  '${job['status']}',
                                  job['stage'] as String?) !=
                              null)
                            Builder(builder: (context) {
                              final action = HomeServicesWorkScreen.nextAction(
                                  '${job['status']}', job['stage'] as String?)!;
                              return FilledButton(
                                key: ValueKey(
                                    '${action.toLowerCase()}-${job['id']}'),
                                onPressed:
                                    _busy ? null : () => _act(job, action),
                                child: Text(_label(s, action)),
                              );
                            }),
                          if (job['status'] == 'CONFIRMED' &&
                              job['version'] is int)
                            TextButton(
                              key: ValueKey('decline-${job['id']}'),
                              onPressed: _busy ? null : () => _decline(job),
                              child: Text(
                                  s.t('Отказаться', 'Бас тарту', 'Decline')),
                            ),
                        ],
                      ),
                    ),
                  ),
              ],
            ),
          );
        },
      ),
    );
  }

  Widget _linkForm(RideStrings s) => Padding(
        padding: const EdgeInsets.all(16),
        child: Column(crossAxisAlignment: CrossAxisAlignment.start, children: [
          Text(s.t(
              'Введите код-приглашение от вашей компании',
              'Компаниядан алған шақыру кодын енгізіңіз',
              'Enter the invite code from your company')),
          const SizedBox(height: 12),
          TextField(
            key: const ValueKey('code'),
            controller: _code,
            textCapitalization: TextCapitalization.characters,
            decoration: InputDecoration(labelText: s.t('Код', 'Код', 'Code')),
          ),
          if (_error != null)
            Text(_error!,
                style: TextStyle(color: Theme.of(context).colorScheme.error)),
          const SizedBox(height: 12),
          FilledButton(
            key: const ValueKey('link'),
            onPressed: _busy ? null : _link,
            child: Text(s.t('Привязать', 'Байлау', 'Link')),
          ),
        ]),
      );
}
