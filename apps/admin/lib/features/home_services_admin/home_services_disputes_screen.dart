import 'package:flutter/material.dart';
import 'package:kunde_api/home_service_photos_api.dart';
import 'package:kunde_auth/auth_repository.dart';
import 'package:kunde_ui/home_service_dispute_panel.dart';
import 'package:kunde_ui/home_service_photo_panel.dart';
import 'package:kunde_ui/ride_strings.dart';

const _adminPath = 'admin/home-services';

/// Queue of Home Services disputes and warranty claims (platform-wide `HOME_SERVICES_OPERATIONS`).
/// Search by order or dispute ID or text; filter by status and kind. A decision is a record only.
class HomeServicesDisputesScreen extends StatefulWidget {
  const HomeServicesDisputesScreen({required this.auth, super.key});

  final AuthRepository auth;

  @override
  State<HomeServicesDisputesScreen> createState() =>
      _HomeServicesDisputesScreenState();
}

class _HomeServicesDisputesScreenState
    extends State<HomeServicesDisputesScreen> {
  final _search = TextEditingController();
  String? _status = 'OPEN';
  String? _kind;
  late Future<List<Map<String, dynamic>>> _page = _load();

  @override
  void dispose() {
    _search.dispose();
    super.dispose();
  }

  Future<List<Map<String, dynamic>>> _load() async {
    final query = <String>[
      'limit=50',
      if (_status != null) 'status=$_status',
      if (_kind != null) 'kind=$_kind',
      if (_search.text.trim().isNotEmpty)
        'q=${Uri.encodeQueryComponent(_search.text.trim())}',
    ].join('&');
    final data =
        await widget.auth.authorizedJson('GET', '$_adminPath/disputes?$query');
    return (data as List).cast<Map<String, dynamic>>();
  }

  void _reload() {
    final next = _load();
    setState(() {
      _page = next;
    });
  }

  @override
  Widget build(BuildContext context) {
    final s = RideStrings(context);
    return Scaffold(
      appBar: AppBar(
        title: Text(s.t('Дом и быт: споры', 'Үй және тұрмыс: дауlар',
            'Home services disputes')),
      ),
      body: Column(
        children: [
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 8, 16, 0),
            child: TextField(
              key: const ValueKey('disputes-search'),
              controller: _search,
              textInputAction: TextInputAction.search,
              onSubmitted: (_) => _reload(),
              decoration: InputDecoration(
                prefixIcon: const Icon(Icons.search),
                labelText: s.t('Номер заказа, спора или текст',
                    'Тапсырыс, дау немесе мәтін', 'Order, dispute ID or text'),
              ),
            ),
          ),
          SingleChildScrollView(
            scrollDirection: Axis.horizontal,
            padding: const EdgeInsets.symmetric(horizontal: 16, vertical: 8),
            child: Row(
              children: [
                for (final status in const [null, 'OPEN', 'RESOLVED'])
                  Padding(
                    padding: const EdgeInsets.only(right: 8),
                    child: ChoiceChip(
                      key: ValueKey('status-${status ?? 'ALL'}'),
                      label: Text(switch (status) {
                        'OPEN' => s.t('Открытые', 'Ашық', 'Open'),
                        'RESOLVED' => s.t('Решённые', 'Шешілген', 'Resolved'),
                        _ => s.t('Все', 'Барлығы', 'All'),
                      }),
                      selected: _status == status,
                      onSelected: (_) {
                        _status = status;
                        _reload();
                      },
                    ),
                  ),
                for (final kind in homeServiceDisputeKinds)
                  Padding(
                    padding: const EdgeInsets.only(right: 8),
                    child: FilterChip(
                      key: ValueKey('kind-$kind'),
                      label: Text(disputeKindLabel(s, kind)),
                      selected: _kind == kind,
                      onSelected: (on) {
                        _kind = on ? kind : null;
                        _reload();
                      },
                    ),
                  ),
              ],
            ),
          ),
          Expanded(
            child: FutureBuilder<List<Map<String, dynamic>>>(
              future: _page,
              builder: (context, snapshot) {
                if (snapshot.connectionState != ConnectionState.done) {
                  return const Center(child: CircularProgressIndicator());
                }
                if (snapshot.hasError) {
                  return Center(
                    child: Column(
                      mainAxisSize: MainAxisSize.min,
                      children: [
                        Text(s.t('Не удалось загрузить', 'Жүктелмеді',
                            'Could not load')),
                        TextButton(
                          key: const ValueKey('disputes-retry'),
                          onPressed: _reload,
                          child: Text(s.t('Повторить', 'Қайталау', 'Retry')),
                        ),
                      ],
                    ),
                  );
                }
                final items = snapshot.data!;
                if (items.isEmpty) {
                  return Center(
                    child: Text(
                        s.t('Обращений нет', 'Өтініштер жоқ', 'No disputes')),
                  );
                }
                return ListView.builder(
                  itemCount: items.length,
                  itemBuilder: (context, index) {
                    final d = items[index];
                    final resolved = d['status'] == 'RESOLVED';
                    return ListTile(
                      key: ValueKey('dispute-row-${d['id']}'),
                      leading: Icon(resolved
                          ? Icons.check_circle_outline
                          : Icons.report_problem_outlined),
                      title: Text(disputeKindLabel(s, d['kind'] as String)),
                      subtitle: Text(
                        '${d['description']}',
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                      ),
                      trailing: const Icon(Icons.chevron_right),
                      onTap: () async {
                        await Navigator.of(context).push<void>(
                          MaterialPageRoute(
                            builder: (_) => _DisputeCase(
                              auth: widget.auth,
                              bookingId: d['bookingId'] as String,
                            ),
                          ),
                        );
                        if (mounted) _reload();
                      },
                    );
                  },
                );
              },
            ),
          ),
        ],
      ),
    );
  }
}

/// One order's disputes with their messages, the decision form and the order's photo report.
class _DisputeCase extends StatelessWidget {
  const _DisputeCase({required this.auth, required this.bookingId});

  final AuthRepository auth;
  final String bookingId;

  @override
  Widget build(BuildContext context) {
    final s = RideStrings(context);
    return Scaffold(
      appBar: AppBar(
        title: Text(s.t(
            'Обращение по заказу', 'Тапсырыс бойынша өтініш', 'Order dispute')),
      ),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          HomeServiceDisputePanel(
            key: ValueKey('case-$bookingId'),
            request: auth.authorizedJson,
            path: '$_adminPath/orders/$bookingId/disputes',
            canOpen: false,
            canResolve: true,
          ),
          HomeServicePhotoPanel(
            key: ValueKey('case-photos-$bookingId'),
            api: HomeServicePhotosApi(auth),
            path: '$_adminPath/orders/$bookingId/photos',
          ),
        ],
      ),
    );
  }
}
