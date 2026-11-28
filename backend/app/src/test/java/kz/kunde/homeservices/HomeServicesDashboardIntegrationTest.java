package kz.kunde.homeservices;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.util.List;
import java.util.UUID;
import kz.kunde.auth.PhoneAuthProperties;
import kz.kunde.booking.BookingDemoSeeder;
import kz.kunde.food.FoodDemoSeeder;
import kz.kunde.partner.PartnerOpsDemoSeeder;
import kz.kunde.platform.FeatureToggles;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

/**
 * Admin dashboard KPIs over HTTP against PostgreSQL: server-side aggregation, GMV with accepted extra work, period and city filters,
 * problem orders, and the platform-wide grant requirement. Synthetic data; rolls back. Run alone: ./gradlew :app:test --tests 'kz.kunde.homeservices.HomeServicesDashboardIntegrationTest'.
 */
@Transactional
@SpringBootTest(properties = {
        "app.environment=test",
        "app.identity.consumer-enabled=true",
        "app.food.enabled=true",
        "app.booking.enabled=true",
        "app.home-services.enabled=true",
        "app.auth.phone.enabled=true",
        "app.auth.phone.secret=synthetic-test-secret-synthetic-test-secret",
        "app.auth.phone.dev-otp.enabled=true",
        "app.auth.phone.dev-otp.skip-throttle=true",
        "app.auth.phone.dev-otp.allowed-phones=+77000000002,+77000000003,+77000000431,+77000000432,+77000000433,+77000000435,+77000000434",
        "app.security.rate-limit.requests=100000",
        "app.security.authenticated-rate-limit.requests=100000"
})
@AutoConfigureMockMvc
class HomeServicesDashboardIntegrationTest {
    static final String CUSTOMER_PHONE = "+77000000433";

    @Autowired MockMvc http;
    @Autowired JdbcTemplate db;
    @Autowired PhoneAuthProperties auth;
    @Autowired Environment env;
    @Autowired FeatureToggles toggles;

    String ops;          // +77000000431 with HOME_SERVICES_OPERATIONS
    String catalogOnly;  // +77000000435 with HOME_SERVICES_CATALOG only
    String plain;        // +77000000432, a plain account
    String customer;     // +77000000433
    String otherCustomer; // +77000000003 (partner B owner acting as a second customer)
    String executor;     // +77000000434, linked to the master of the first order
    String executorUser;
    String opsUser;
    String owner;        // +77000000002, owner of partner A (the cleaning venue)
    String stranger;     // +77000000003, owner of partner B
    UUID partnerA;
    UUID partnerB;
    String service;
    String slots;

    @BeforeEach
    void seed() throws Exception {
        toggles.invalidate();
        db.update("DELETE FROM identity.otp_challenges WHERE phone_e164 IN ('+77000000002','+77000000003','+77000000431','+77000000432','+77000000433','+77000000434','+77000000435')");
        for (String file : new String[] {"food/demo-catalog.json", "food/partner-demo-catalog.json", "food/flowers-demo-catalog.json"}) {
            try (var in = new ClassPathResource(file).getInputStream()) { new FoodDemoSeeder(db).seed(new ObjectMapper().readTree(in)); }
        }
        for (String file : new String[] {"booking/demo-venues.json", "booking/partner-demo-venues.json"}) {
            try (var in = new ClassPathResource(file).getInputStream()) { new BookingDemoSeeder(db).seed(new ObjectMapper().readTree(in)); }
        }
        partnerA = new PartnerOpsDemoSeeder(db, auth, env).seed();
        partnerB = db.queryForObject("select id from marketplace.partners where display_name = 'Демо-партнёр Б (синтетика)'", UUID.class);
        db.update("update marketplace.booking_venues set partner_id = ? where slug = 'home-clean-demo'", partnerA);
        service = db.queryForObject("select s.id::text from marketplace.booking_services s join marketplace.booking_venues v on v.id = s.venue_id "
                + "where v.slug = 'home-clean-demo' and s.name = 'Генеральная уборка'", String.class);
        String opsLogin = loginBody("+77000000431");
        opsUser = subject(opsLogin);
        ops = adminWith(opsLogin, "HOME_SERVICES_OPERATIONS");
        catalogOnly = adminWith(loginBody("+77000000435"), "HOME_SERVICES_CATALOG");
        plain = login("+77000000432");
        customer = login(CUSTOMER_PHONE);
        owner = login("+77000000002");
        otherCustomer = login("+77000000003");
        stranger = otherCustomer;
        String executorLogin = loginBody("+77000000434");
        executor = JsonPath.read(executorLogin, "$.accessToken");
        executorUser = subject(executorLogin);
        slots = firstSlot();
    }

    @AfterEach
    void tearDown() {
        toggles.invalidate();
    }

    // ---- helpers

    private String body(ResultActions r) throws Exception { return r.andReturn().getResponse().getContentAsString(); }

    private String loginBody(String phone) throws Exception {
        http.perform(post("/api/v1/auth/otp/request").contentType(MediaType.APPLICATION_JSON).content("{\"phone\":\"" + phone + "\"}"))
                .andExpect(status().isAccepted());
        return body(http.perform(post("/api/v1/auth/otp/verify").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\"}")).andExpect(status().isOk()));
    }

    private String login(String phone) throws Exception { return JsonPath.read(loginBody(phone), "$.accessToken"); }

    private static String subject(String loginBody) throws Exception {
        return com.nimbusds.jwt.SignedJWT.parse((String) JsonPath.read(loginBody, "$.accessToken")).getJWTClaimsSet().getSubject();
    }

    private String adminWith(String loginBody, String permission) throws Exception {
        db.update("INSERT INTO identity.admin_grants (user_id, permission, reason) VALUES (?::uuid, ?, 'synthetic DEV admin')", subject(loginBody), permission);
        return JsonPath.read(body(http.perform(post("/api/v1/auth/token/refresh").contentType(MediaType.APPLICATION_JSON)
                .content("{\"refreshToken\":\"" + JsonPath.read(loginBody, "$.refreshToken") + "\"}"))), "$.accessToken");
    }

    private ResultActions call(String method, String path, String token, String json) throws Exception {
        var request = "POST".equals(method) ? post(path) : get(path);
        request.contentType(MediaType.APPLICATION_JSON);
        if (json != null) { request.content(json); }
        if (token != null) { request.header("Authorization", "Bearer " + token); }
        return http.perform(request);
    }

    private String venueId() {
        return db.queryForObject("select id::text from marketplace.booking_venues where slug = 'home-clean-demo'", String.class);
    }

    private String firstSlot() throws Exception {
        for (int offset = 1; offset < 7; offset++) {
            var date = java.time.LocalDate.now(java.time.ZoneId.of("Asia/Almaty")).plusDays(offset);
            String found = body(call("GET", "/api/v1/booking/slots?venueId=" + venueId() + "&serviceId=" + service + "&date=" + date, null, null));
            if (!"[]".equals(found)) { return found; }
        }
        throw new IllegalStateException("no free slot in the next week");
    }

    private String bookingJson(String masterId, String startsAt) {
        return "{\"venueId\":\"" + venueId() + "\",\"serviceId\":\"" + service + "\",\"masterId\":\"" + masterId
                + "\",\"startsAt\":\"" + startsAt + "\",\"addressText\":\"Алматы, ул. Тестовая 1\",\"areaSqm\":50}";
    }

    /** Orders the first slot for the first master; the master is linked to the synthetic executor account. */
    private String orderFor(String token, String key) throws Exception {
        String masterId = JsonPath.read(slots, "$[0].masterId");
        String booking = JsonPath.read(body(http.perform(post("/api/v1/booking/bookings").header("Authorization", "Bearer " + token)
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(bookingJson(masterId, JsonPath.read(slots, "$[0].startsAt"))))
                .andExpect(status().isCreated())), "$.id");
        return booking;
    }

    private String confirm(String booking) {
        db.update("update transactions.bookings set status = 'CONFIRMED' where id = ?::uuid", booking);
        return booking;
    }

    private long version(String booking) {
        return db.queryForObject("select version from transactions.bookings where id = ?::uuid", Long.class, booking);
    }

    private String statusOf(String booking) {
        return db.queryForObject("select status from transactions.bookings where id = ?::uuid", String.class, booking);
    }

    private String orders(String suffix) { return "/api/v1/admin/home-services/orders" + suffix; }

    private String masterOtherThan(String booking) {
        return db.queryForObject("select m.id::text from marketplace.booking_masters m join marketplace.booking_master_services ms on ms.master_id = m.id "
                + "and ms.service_id = (select service_id from transactions.bookings where id = ?::uuid) "
                + "where m.venue_id = (select venue_id from transactions.bookings where id = ?::uuid) and m.active and m.online "
                + "and m.id <> (select master_id from transactions.bookings where id = ?::uuid) order by m.name limit 1", String.class, booking, booking, booking);
    }

    private static org.springframework.test.web.servlet.ResultMatcher clientError() {
        return result -> assertThat(result.getResponse().getStatus()).isBetween(400, 499);
    }

    // ---- helpers


    private static final String DASH = "/api/v1/admin/home-services/dashboard";

    private String completed(String booking) {
        db.update("update transactions.bookings set status = 'COMPLETED' where id = ?::uuid", booking);
        return booking;
    }

    private int count;

    /** Orders the first slot, then moves the booking into the past so the next order can take the same slot. */
    private String order(String key) throws Exception {
        String masterId = JsonPath.read(slots, "$[0].masterId");
        String booking = confirm(JsonPath.read(body(http.perform(post("/api/v1/booking/bookings").header("Authorization", "Bearer " + customer)
                .header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON)
                .content(bookingJson(masterId, JsonPath.read(slots, "$[0].startsAt")))).andExpect(status().isCreated())), "$.id"));
        db.update("update transactions.bookings set starts_at = starts_at - make_interval(days => ?), ends_at = ends_at - make_interval(days => ?) where id = ?::uuid",
                7 * ++count, 7 * count, booking);
        return booking;
    }

    @Test
    void kpisAreAggregatedOnTheServerFromRealOrders() throws Exception {
        call("GET", DASH, ops, null).andExpect(status().isOk()).andExpect(jsonPath("$.kpi.newOrders").value(0))
                .andExpect(jsonPath("$.kpi.averageCheckMinor").doesNotExist()).andExpect(jsonPath("$.kpi.averageRating").doesNotExist())
                .andExpect(jsonPath("$.kpi.averageArrivalMinutes").doesNotExist());

        String done = completed(order("dash-order-00000000000001"));
        String cancelled = order("dash-order-00000000000002");
        db.update("update transactions.bookings set status = 'CANCELLED', cancelled_at = now(), cancelled_by = 'CUSTOMER' where id = ?::uuid", cancelled);
        order("dash-order-00000000000003");
        long base = db.queryForObject("select price_minor from transactions.bookings where id = ?::uuid", Long.class, done);
        // accepted extra work belongs to GMV and the average check; pending does not
        String master = db.queryForObject("select master_id::text from transactions.bookings where id = ?::uuid", String.class, done);
        UUID venue = db.queryForObject("select venue_id from transactions.bookings where id = ?::uuid", UUID.class, done);
        insertEstimate(done, venue, 1, "ACCEPTED", 250000);
        insertEstimate(done, venue, 2, "PENDING", 999999);

        call("GET", DASH, ops, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.kpi.newOrders").value(3))
                .andExpect(jsonPath("$.kpi.completedOrders").value(1))
                .andExpect(jsonPath("$.kpi.cancelledOrders").value(1))
                .andExpect(jsonPath("$.kpi.activeOrders").value(1))
                .andExpect(jsonPath("$.kpi.gmvMinor").value(base + 250000))
                .andExpect(jsonPath("$.kpi.averageCheckMinor").value(base + 250000))
                .andExpect(jsonPath("$.kpi.partners").value(org.hamcrest.Matchers.greaterThanOrEqualTo(1)))
                .andExpect(jsonPath("$.days[0].created").value(3)).andExpect(jsonPath("$.days[0].cancelled").value(1))
                .andExpect(jsonPath("$.services[0].orders").value(3))
                .andExpect(jsonPath("$.recent.length()").value(3));

        // an open support case is a problem order and is counted
        db.update("insert into support.cases (owner_user_id, category, message, idempotency_key, request_sha256, home_booking_id, home_reason) "
                + "values (?::uuid, 'HOME_COMPLAINT', 'x', ?, repeat('a', 64), ?::uuid, 'QUALITY')", executorUser, "synthetic-dashboard-case-1", done);
        call("GET", DASH, ops, null).andExpect(jsonPath("$.kpi.openDisputes").value(1)).andExpect(jsonPath("$.kpi.disputesInPeriod").value(1))
                .andExpect(jsonPath("$.problems[0].reason").value("OPEN_DISPUTE"));

        // a published review feeds the rating
        db.update("insert into marketplace.home_service_reviews (booking_id, service_id, venue_id, partner_id, master_id, user_id, rating) "
                + "select id, service_id, venue_id, ?::uuid, ?::uuid, user_id, 4 from transactions.bookings where id = ?::uuid", partnerA, master, done);
        call("GET", DASH, ops, null).andExpect(jsonPath("$.kpi.averageRating").value(4.0)).andExpect(jsonPath("$.kpi.ratingCount").value(1));
    }

    private void insertEstimate(String booking, UUID venue, int sequence, String status, long total) {
        db.update("""
                insert into marketplace.home_service_estimates (id, booking_id, venue_id, proposed_by, idempotency_key, request_sha256, sequence, kind, reason, total_minor, status, decided_at)
                values (?::uuid, ?::uuid, ?, ?::uuid, ?::uuid, decode(repeat('00', 32), 'hex'), ?, 'EXTRA_WORK', 'synthetic', ?, ?, case when ? = 'PENDING' then null else now() end)
                """, UUID.randomUUID(), booking, venue, executorUser, UUID.randomUUID(), sequence, total, status, status);
    }

    @Test
    void periodAndCityFiltersNarrowTheNumbers() throws Exception {
        String booking = order("dash-order-00000000000004");
        UUID city = UUID.randomUUID();
        call("GET", DASH + "?city=" + city, ops, null).andExpect(status().isOk()).andExpect(jsonPath("$.kpi.newOrders").value(0))
                .andExpect(jsonPath("$.kpi.partners").value(0)).andExpect(jsonPath("$.days.length()").value(0));
        call("GET", DASH + "?from=2020-01-01&to=2020-01-31", ops, null).andExpect(jsonPath("$.kpi.newOrders").value(0));
        call("GET", DASH + "?from=2020-02-01&to=2020-01-01", ops, null).andExpect(status().isBadRequest());
        call("GET", DASH + "?from=2018-01-01&to=2020-01-01", ops, null).andExpect(status().isBadRequest());
        call("GET", DASH, ops, null).andExpect(jsonPath("$.kpi.newOrders").value(1));
        // a confirmed order without a master that starts soon is a problem
        db.update("update transactions.bookings set master_id = null, home_initial_master_id = null, starts_at = now() + interval '3 hours', ends_at = now() + interval '4 hours' where id = ?::uuid", booking);
        call("GET", DASH, ops, null).andExpect(jsonPath("$.problems[0].reason").value("UNASSIGNED_SOON"));
    }

    @Test
    void onlyAPlatformWideGrantReadsTheDashboard() throws Exception {
        call("GET", DASH, null, null).andExpect(status().isUnauthorized());
        call("GET", DASH, plain, null).andExpect(status().isForbidden());
        call("GET", DASH, catalogOnly, null).andExpect(status().isForbidden());
        call("GET", DASH, owner, null).andExpect(status().isForbidden());
    }
}
