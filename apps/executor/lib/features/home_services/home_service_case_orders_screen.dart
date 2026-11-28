import 'package:flutter/material.dart';
import 'package:kunde_api/home_service_cases_api.dart';
import 'package:kunde_auth/auth_repository.dart';
import 'package:kunde_ui/home_service_cases_panel.dart';
import 'package:kunde_ui/ride_strings.dart';

class HomeServiceCaseOrdersScreen extends StatefulWidget {
  const HomeServiceCaseOrdersScreen({required this.auth, super.key});

  final AuthRepository auth;

  @override
  State<HomeServiceCaseOrdersScreen> createState() =>
      _HomeServiceCaseOrdersScreenState();
}

class _HomeServiceCaseOrdersScreenState
    extends State<HomeServiceCaseOrdersScreen> {
  late Future<List<Map<String, dynamic>>> _orders = _load();

  Future<List<Map<String, dynamic>>> _load() async => (await widget.auth
          .authorizedJson('GET', 'executor/home-services/case-orders') as List)
      .cast<Map<String, dynamic>>();

  void _reload() {
    final result = _load();
    setState(() {
      _orders = result;
    });
  }

  @override
  Widget build(BuildContext context) {
    final s = RideStrings(context);
    return Scaffold(
      appBar: AppBar(
          title: Text(s.t(
              'Обращения по выполненным заказам',
              'Аяқталған тапсырыстар бойынша өтініштер',
              'Completed job cases'))),
      body: FutureBuilder<List<Map<String, dynamic>>>(
        future: _orders,
        builder: (context, snapshot) {
          if (snapshot.hasError) {
            return Center(
              child: TextButton(onPressed: _reload, child: Text(s.retry)),
            );
          }
          if (!snapshot.hasData) {
            return const Center(child: CircularProgressIndicator());
          }
          final orders = snapshot.data!;
          return ListView(
            padding: const EdgeInsets.all(16),
            children: [
              if (orders.isEmpty)
                Text(s.t('Обращений пока нет', 'Өтініштер әзірге жоқ',
                    'No cases yet')),
              for (final order in orders)
                Card(
                  child: Column(
                    crossAxisAlignment: CrossAxisAlignment.stretch,
                    children: [
                      ListTile(
                        title: Text(order['serviceName'] as String),
                        subtitle: Text(MaterialLocalizations.of(context)
                            .formatMediumDate(
                                DateTime.parse(order['startsAt'] as String)
                                    .toLocal())),
                      ),
                      HomeServiceCasesPanel(
                        key: ValueKey('completed-cases-${order['id']}'),
                        api: HomeServiceCasesApi(widget.auth),
                        path:
                            'executor/home-services/jobs/${order['id']}/cases',
                      ),
                    ],
                  ),
                ),
            ],
          );
        },
      ),
    );
  }
}
