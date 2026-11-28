package kz.kunde.homeservices;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.List;
import java.util.UUID;
import kz.kunde.platform.ApiException;
import kz.kunde.platform.authz.AdminGrants;
import kz.kunde.platform.support.SupportCaseDirectory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Server-side KPIs of Home Services for Admin (platform-wide {@code HOME_SERVICES_OPERATIONS}). Orders are counted by creation date in
 * Almaty time. GMV and the average check include accepted extra work. Platform revenue is deliberately absent: there is no verified
 * financial data. The arrival time is {@code null} because a visit is deleted when the order completes, so it is never invented.
 */
@RestController
@RequestMapping("/api/v1/admin/home-services/dashboard")
@PreAuthorize("@adminAccessPolicy.allowed(authentication)")
@ConditionalOnProperty(name = {"app.home-services.enabled", "app.booking.enabled", "app.identity.consumer-enabled", "app.auth.phone.enabled"},
        havingValue = "true")
class HomeServicesAdminDashboardController {
    private static final ZoneId ALMATY = ZoneId.of("Asia/Almaty");
    private static final int MAX_DAYS = 366;

    record Kpi(long partners, long masters, long newOrders, long activeOrders, long completedOrders, long cancelledOrders,
            Long averageCheckMinor, long gmvMinor, Double averageRating, long ratingCount, long openDisputes, long disputesInPeriod,
            Double averageAssignMinutes, Double averageArrivalMinutes) {}
    record Day(LocalDate date, long created, long cancelled) {}
    record Share(String name, long orders) {}
    record Recent(UUID id, String bookingNumber, String serviceName, String venueName, String status, long priceMinor, OffsetDateTime createdAt) {}
    record Problem(UUID bookingId, String bookingNumber, String reason, OffsetDateTime since) {}
    record Dashboard(LocalDate from, LocalDate to, UUID city, Kpi kpi, List<Day> days, List<Share> services, List<Recent> recent,
            List<Problem> problems) {}

    private final JdbcTemplate db;
    private final AdminGrants grants;
    private final SupportCaseDirectory supportCases;

    HomeServicesAdminDashboardController(JdbcTemplate db, AdminGrants grants, SupportCaseDirectory supportCases) {
        this.db = db;
        this.grants = grants;
        this.supportCases = supportCases;
    }

    @GetMapping
    @Transactional(readOnly = true)
    ResponseEntity<Dashboard> dashboard(@AuthenticationPrincipal Jwt principal, @RequestParam(required = false) LocalDate from,
            @RequestParam(required = false) LocalDate to, @RequestParam(required = false) UUID city) {
        UUID admin;
        try {
            admin = UUID.fromString(principal.getSubject());
        } catch (RuntimeException invalid) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ADMIN_FORBIDDEN", "Access is not allowed");
        }
        grants.require(admin, AdminGrants.Permission.HOME_SERVICES_OPERATIONS);
        LocalDate end = to == null ? LocalDate.now(ALMATY) : to;
        LocalDate start = from == null ? end.minusDays(29) : from;
        if (start.isAfter(end) || start.plusDays(MAX_DAYS).isBefore(end)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PERIOD_INVALID", "Choose a period of at most " + MAX_DAYS + " days");
        }
        OffsetDateTime since = start.atStartOfDay(ALMATY).toOffsetDateTime();
        OffsetDateTime until = end.plusDays(1).atStartOfDay(ALMATY).toOffsetDateTime();
        // Every query shares this scope: cleaning orders created in the period, optionally in one city.
        String scope = """
                from transactions.bookings b join marketplace.booking_venues v on v.id = b.venue_id
                where b.category = 'CLEANING' and b.created_at >= ? and b.created_at < ? and (?::uuid is null or v.city_id = ?::uuid)
                """;
        Object[] a = {since, until, city, city};

        var row = db.queryForMap("""
                select count(*) as new_orders,
                       count(*) filter (where b.status in ('CONFIRMED', 'IN_PROGRESS')) as active,
                       count(*) filter (where b.status = 'COMPLETED') as completed,
                       count(*) filter (where b.status = 'CANCELLED') as cancelled,
                       avg(b.price_minor + x.extra) filter (where b.status = 'COMPLETED') as avg_check,
                       coalesce(sum(b.price_minor + x.extra) filter (where b.status = 'COMPLETED'), 0) as gmv
                """ + scope.replace("where b.category", "cross join lateral (select coalesce(sum(e.total_minor), 0) as extra from marketplace.home_service_estimates e where e.booking_id = b.id and e.status = 'ACCEPTED') x where b.category"), a);
        long partners = db.queryForObject("""
                select count(distinct v.partner_id) from marketplace.booking_venues v
                where v.category = 'CLEANING' and v.partner_id is not null and (?::uuid is null or v.city_id = ?::uuid)
                """, Long.class, city, city);
        long masters = db.queryForObject("""
                select count(*) from marketplace.booking_masters m join marketplace.booking_venues v on v.id = m.venue_id
                where v.category = 'CLEANING' and m.active and (?::uuid is null or v.city_id = ?::uuid)
                """, Long.class, city, city);
        var rating = db.queryForMap("""
                select avg(r.rating)::float8 as average, count(*) as total
                from marketplace.home_service_reviews r join marketplace.booking_venues v on v.id = r.venue_id
                where r.status = 'PUBLISHED' and r.created_at >= ? and r.created_at < ? and (?::uuid is null or v.city_id = ?::uuid)
                """, a);
        var caseStats = supportCases.homeCaseStats(city, since, until);
        Double assign = db.queryForObject("""
                select (avg(extract(epoch from (first_assignment - created_at))) / 60)::float8 from (
                    select b.created_at, (select min(e.occurred_at) from transactions.booking_events e
                                          where e.booking_id = b.id and e.to_master_id is not null) as first_assignment
                """ + scope + """
                ) t where first_assignment is not null
                """, Double.class, a);

        var days = db.query("""
                select (b.created_at at time zone 'Asia/Almaty')::date as day, count(*) as created, count(*) filter (where b.status = 'CANCELLED') as cancelled
                """ + scope + " group by 1 order by 1",
                (rs, n) -> new Day(rs.getObject(1, LocalDate.class), rs.getLong(2), rs.getLong(3)), a);
        var services = db.query("select b.service_name, count(*) as orders " + scope + " group by 1 order by 2 desc, 1 limit 8",
                (rs, n) -> new Share(rs.getString(1), rs.getLong(2)), a);
        var recent = db.query("select b.id, b.booking_number, b.service_name, b.venue_name, b.status, b.price_minor, b.created_at " + scope
                + " order by b.created_at desc, b.id limit 10",
                (rs, n) -> new Recent(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getString(4), rs.getString(5), rs.getLong(6),
                        rs.getObject(7, OffsetDateTime.class)), a);
        var problems = new java.util.ArrayList<Problem>();
        var caseOrders = supportCases.openHomeCaseOrders(city, 20);
        if (!caseOrders.isEmpty()) {
            var numbers = new java.util.HashMap<UUID, String>();
            String ids = caseOrders.stream().map(order -> order.orderId().toString()).collect(java.util.stream.Collectors.joining(",", "{", "}"));
            db.query("select id, booking_number from transactions.bookings where id = any(?::uuid[])",
                    rs -> { numbers.put(rs.getObject(1, UUID.class), rs.getString(2)); }, ids);
            caseOrders.forEach(order -> problems.add(new Problem(order.orderId(), numbers.get(order.orderId()), "OPEN_DISPUTE", order.since())));
        }
        problems.addAll(db.query("""
                select b.id, b.booking_number, 'UNASSIGNED_SOON', b.starts_at
                from transactions.bookings b join marketplace.booking_venues v on v.id = b.venue_id
                where b.category = 'CLEANING' and b.status = 'CONFIRMED' and b.master_id is null
                  and b.starts_at < now() + interval '24 hours' and (?::uuid is null or v.city_id = ?::uuid)
                order by 4 limit 20
                """, (rs, n) -> new Problem(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getObject(4, OffsetDateTime.class)),
                city, city));
        problems.sort(java.util.Comparator.comparing(Problem::since));
        var topProblems = List.copyOf(problems.subList(0, Math.min(20, problems.size())));

        Number avgCheck = (Number) row.get("avg_check");
        var kpi = new Kpi(partners, masters, ((Number) row.get("new_orders")).longValue(), ((Number) row.get("active")).longValue(),
                ((Number) row.get("completed")).longValue(), ((Number) row.get("cancelled")).longValue(),
                avgCheck == null ? null : Math.round(avgCheck.doubleValue()), ((Number) row.get("gmv")).longValue(),
                rating.get("average") == null ? null : ((Number) rating.get("average")).doubleValue(), ((Number) rating.get("total")).longValue(),
                caseStats.open(), caseStats.inPeriod(), assign, null);
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(new Dashboard(start, end, city, kpi, days, services, recent, topProblems));
    }
}
