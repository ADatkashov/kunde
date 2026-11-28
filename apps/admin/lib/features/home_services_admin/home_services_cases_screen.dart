import 'package:flutter/material.dart';
import 'package:kunde_api/home_service_cases_api.dart';
import 'package:kunde_api/home_service_photos_api.dart';
import 'package:kunde_auth/auth_repository.dart';
import 'package:kunde_ui/home_service_cases_panel.dart';
import 'package:kunde_ui/home_service_photo_panel.dart';
import 'package:kunde_ui/ride_strings.dart';

const _adminPath = 'admin/home-services';

/// Queue of Home Services cases: complaints, disputes and warranty claims, one system (`support.cases`).
/// Platform-wide `HOME_SERVICES_OPERATIONS`. Search by order or case ID or text; filter by status and kind. A decision is a record only.
class HomeServicesCasesScreen extends StatefulWidget {
  const HomeServicesCasesScreen({required this.auth, super.key});

  final AuthRepository auth;

  @override
  State<HomeServicesCasesScreen> createState() =>
      _HomeServicesCasesScreenState();
}

class _HomeServicesCasesScreenState extends State<HomeServicesCasesScreen> {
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
        await widget.auth.authorizedJson('GET', '$_adminPath/cases?$query');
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
        title: Text(s.t('Дом и быт: обращения', 'Үй және тұрмыс: өтініштер',
            'Home services cases')),
      ),
      body: Column(
        children: [
          Padding(
            padding: const EdgeInsets.fromLTRB(16, 8, 16, 0),
            child: TextField(
              key: const ValueKey('cases-search'),
              controller: _search,
              textInputAction: TextInputAction.search,
              onSubmitted: (_) => _reload(),
              decoration: InputDecoration(
                prefixIcon: const Icon(Icons.search),
                labelText: s.t('Номер заказа, обращения или текст',
                    'Тапсырыс, өтініш немесе мәтін', 'Order, case ID or text'),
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
                for (final kind in const ['COMPLAINT', 'WARRANTY'])
                  Padding(
                    padding: const EdgeInsets.only(right: 8),
                    child: FilterChip(
                      key: ValueKey('kind-$kind'),
                      label: Text(homeServiceCaseKindLabel(s, kind)),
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
                          key: const ValueKey('cases-retry'),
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
                    child:
                        Text(s.t('Обращений нет', 'Өтініштер жоқ', 'No cases')),
                  );
                }
                return ListView.builder(
                  itemCount: items.length,
                  itemBuilder: (context, index) {
                    final d = items[index];
                    final resolved = d['status'] == 'RESOLVED';
                    return ListTile(
                      key: ValueKey('case-row-${d['id']}'),
                      leading: Icon(resolved
                          ? Icons.check_circle_outline
                          : Icons.report_problem_outlined),
                      title: Text(
                          homeServiceCaseReasonLabel(s, d['reason'] as String)),
                      subtitle: Text(
                        '${d['description']}',
                        maxLines: 2,
                        overflow: TextOverflow.ellipsis,
                      ),
                      trailing: const Icon(Icons.chevron_right),
                      onTap: () async {
                        await Navigator.of(context).push<void>(
                          MaterialPageRoute(
                            builder: (_) => _OrderCase(
                              auth: widget.auth,
                              bookingId: d['orderId'] as String,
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

/// One order's cases with their messages, evidence, history, the decision form and the order's photo report.
class _OrderCase extends StatelessWidget {
  const _OrderCase({required this.auth, required this.bookingId});

  final AuthRepository auth;
  final String bookingId;

  @override
  Widget build(BuildContext context) {
    final s = RideStrings(context);
    return Scaffold(
      appBar: AppBar(
        title: Text(s.t(
            'Обращение по заказу', 'Тапсырыс бойынша өтініш', 'Order case')),
      ),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          HomeServiceCasesPanel(
            key: ValueKey('case-$bookingId'),
            api: HomeServiceCasesApi(auth),
            path: '$_adminPath/orders/$bookingId/cases',
            admin: true,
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
