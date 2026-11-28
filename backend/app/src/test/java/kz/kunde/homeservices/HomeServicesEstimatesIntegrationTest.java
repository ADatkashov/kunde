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
 * Estimates and extra work over HTTP against PostgreSQL: server-side totals, who proposes and decides, one pending proposal,
 * idempotency, stale versions, history for Partner and Admin, and that the order price itself never changes. Synthetic data; rolls back. Run alone: ./gradlew :app:test --tests 'kz.kunde.homeservices.HomeServicesEstimatesIntegrationTest'.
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
class HomeServicesEstimatesIntegrationTest {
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


    /** Order in progress; its master is linked to the synthetic executor account. */
    private String workOrder(String key) throws Exception {
        String booking = confirm(orderFor(customer, key));
        String master = db.queryForObject("select master_id::text from transactions.bookings where id = ?::uuid", String.class, booking);
        db.update("update marketplace.booking_masters set user_id = ?::uuid where id = ?::uuid", executorUser, master);
        return booking;
    }

    private String inProgress(String booking) {
        db.update("update transactions.bookings set status = 'IN_PROGRESS' where id = ?::uuid", booking);
        return booking;
    }

    private String customerPath(String booking) { return "/api/v1/home-services/bookings/" + booking + "/estimates"; }
    private String executorPath(String booking) { return "/api/v1/executor/home-services/jobs/" + booking + "/estimates"; }
    private String partnerPath(String booking) { return "/api/v1/partner/partners/" + partnerA + "/home-services/orders/" + booking + "/estimates"; }
    private String adminPath(String booking) { return "/api/v1/admin/home-services/orders/" + booking + "/estimates"; }

    private static final String ITEMS = "[{\"title\":\"Замена сифона\",\"quantity\":2,\"unitPriceMinor\":350000},{\"title\":\"Работа\",\"quantity\":1,\"unitPriceMinor\":500000}]";

    private ResultActions propose(String token, String booking, String key, String kind, String items) throws Exception {
        return http.perform(post(executorPath(booking)).header("Authorization", "Bearer " + token).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"kind\":\"" + kind + "\",\"reason\":\"Найдена протечка под раковиной\",\"items\":" + items + "}"));
    }

    private ResultActions decide(String token, String booking, String estimate, String action, long version) throws Exception {
        return call("POST", customerPath(booking) + "/" + estimate + "/decision", token,
                "{\"action\":\"" + action + "\",\"expectedVersion\":" + version + ",\"note\":\"ok\"}");
    }

    private long price(String booking) {
        return db.queryForObject("select price_minor from transactions.bookings where id = ?::uuid", Long.class, booking);
    }

    // ---- tests

    @Test
    void masterProposesAfterArrivalAndTheServerComputesTotals() throws Exception {
        String booking = workOrder("estimates-order-000000000001");
        String key = UUID.randomUUID().toString();
        long base = price(booking);

        propose(executor, booking, key, "EXTRA_WORK", ITEMS).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ESTIMATE_NOT_ALLOWED"));
        db.update("insert into marketplace.home_service_visits (booking_id, stage, arrived_at) values (?::uuid, 'ARRIVED', now())", booking);
        propose(plain, booking, key, "EXTRA_WORK", ITEMS).andExpect(status().isNotFound());
        propose(customer, booking, key, "EXTRA_WORK", ITEMS).andExpect(status().isNotFound());
        propose(null, booking, key, "EXTRA_WORK", ITEMS).andExpect(status().isUnauthorized());
        propose(executor, booking, key, "EXTRA_WORK", "[]").andExpect(status().isBadRequest());
        propose(executor, booking, key, "EXTRA_WORK", "[{\"title\":\"\",\"quantity\":1,\"unitPriceMinor\":100}]").andExpect(status().isBadRequest());
        propose(executor, booking, key, "EXTRA_WORK", "[{\"title\":\"x\",\"quantity\":0,\"unitPriceMinor\":100}]").andExpect(status().isBadRequest());
        propose(executor, booking, key, "EXTRA_WORK", "[{\"title\":\"x\",\"quantity\":1,\"unitPriceMinor\":-5}]").andExpect(status().isBadRequest());
        // 1000 x 10_000_000_000 per line, 20 lines overflow the cap
        String big = "{\"title\":\"x\",\"quantity\":1000,\"unitPriceMinor\":10000000000}";
        propose(executor, booking, key, "EXTRA_WORK", "[" + big + "," + big + "]").andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value("ESTIMATE_TOTAL_INVALID"));

        propose(executor, booking, key, "DIAGNOSTIC", ITEMS).andExpect(status().isCreated())
                .andExpect(jsonPath("$.estimates[0].totalMinor").value(1200000))
                .andExpect(jsonPath("$.estimates[0].items[0].lineTotalMinor").value(700000))
                .andExpect(jsonPath("$.estimates[0].status").value("PENDING"))
                .andExpect(jsonPath("$.summary.basePriceMinor").value(base))
                .andExpect(jsonPath("$.summary.pendingExtraMinor").value(1200000))
                .andExpect(jsonPath("$.summary.finalPriceMinor").value(base)); // pending does not change the price
        propose(executor, booking, key, "DIAGNOSTIC", ITEMS).andExpect(status().isOk()).andExpect(jsonPath("$.estimates.length()").value(1));
        propose(executor, booking, key, "DIAGNOSTIC", "[{\"title\":\"Иное\",\"quantity\":1,\"unitPriceMinor\":1}]").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ESTIMATE_IDEMPOTENCY_CONFLICT"));
        propose(executor, booking, UUID.randomUUID().toString(), "EXTRA_WORK", ITEMS).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ESTIMATE_PENDING"));
        assertThat(price(booking)).isEqualTo(base);
    }

    @Test
    void onlyTheCustomerDecidesAndTheFinalPriceIsBasePlusAccepted() throws Exception {
        String booking = inProgress(workOrder("estimates-order-000000000002"));
        long base = price(booking);
        String id = JsonPath.read(body(propose(executor, booking, UUID.randomUUID().toString(), "EXTRA_WORK", ITEMS).andExpect(status().isCreated())), "$.estimates[0].id");

        decide(otherCustomer, booking, id, "ACCEPT", 0).andExpect(status().isNotFound());
        call("POST", customerPath(booking) + "/" + id + "/decision", executor, "{\"action\":\"ACCEPT\",\"expectedVersion\":0}").andExpect(status().isNotFound());
        decide(customer, booking, id, "MAYBE", 0).andExpect(status().isBadRequest());
        decide(customer, booking, id, "ACCEPT", 7).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ESTIMATE_VERSION_CONFLICT"));
        decide(customer, booking, UUID.randomUUID().toString(), "ACCEPT", 0).andExpect(status().isNotFound());

        decide(customer, booking, id, "ACCEPT", 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.estimates[0].status").value("ACCEPTED"))
                .andExpect(jsonPath("$.summary.acceptedExtraMinor").value(1200000))
                .andExpect(jsonPath("$.summary.pendingExtraMinor").value(0))
                .andExpect(jsonPath("$.summary.finalPriceMinor").value(base + 1200000));
        decide(customer, booking, id, "ACCEPT", 0).andExpect(status().isOk()).andExpect(jsonPath("$.summary.finalPriceMinor").value(base + 1200000));
        decide(customer, booking, id, "REJECT", 1).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ESTIMATE_DECIDED"));
        call("POST", executorPath(booking) + "/" + id + "/withdraw", executor, "{}").andExpect(status().isConflict());
        assertThat(price(booking)).isEqualTo(base);
        assertThat(db.queryForObject("select count(*) from marketplace.home_service_estimate_events where estimate_id = ?::uuid", Integer.class, id)).isEqualTo(2);

        // a second proposal is rejected: the final price keeps only the accepted one, and history keeps both
        String second = JsonPath.read(body(propose(executor, booking, UUID.randomUUID().toString(), "EXTRA_WORK",
                "[{\"title\":\"Доп. кран\",\"quantity\":1,\"unitPriceMinor\":900000}]").andExpect(status().isCreated())), "$.estimates[1].id");
        decide(customer, booking, second, "REJECT", 0).andExpect(status().isOk())
                .andExpect(jsonPath("$.estimates[1].status").value("REJECTED")).andExpect(jsonPath("$.estimates[1].decisionNote").value("ok"))
                .andExpect(jsonPath("$.summary.finalPriceMinor").value(base + 1200000));
    }

    @Test
    void masterWithdrawsAPendingProposalAndItCannotBeDecidedAfterwards() throws Exception {
        String booking = inProgress(workOrder("estimates-order-000000000003"));
        String id = JsonPath.read(body(propose(executor, booking, UUID.randomUUID().toString(), "EXTRA_WORK", ITEMS).andExpect(status().isCreated())), "$.estimates[0].id");
        call("POST", executorPath(booking) + "/" + id + "/withdraw", plain, "{}").andExpect(status().isNotFound());
        call("POST", executorPath(booking) + "/" + id + "/withdraw", executor, "{}").andExpect(status().isOk()).andExpect(jsonPath("$.estimates[0].status").value("WITHDRAWN"));
        call("POST", executorPath(booking) + "/" + id + "/withdraw", executor, "{}").andExpect(status().isOk());
        decide(customer, booking, id, "ACCEPT", 1).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ESTIMATE_DECIDED"));
        // a new proposal is possible again
        propose(executor, booking, UUID.randomUUID().toString(), "EXTRA_WORK", ITEMS).andExpect(status().isCreated()).andExpect(jsonPath("$.estimates.length()").value(2));
    }

    @Test
    void historyIsVisibleToParticipantsAndStaffOnly() throws Exception {
        String booking = inProgress(workOrder("estimates-order-000000000004"));
        propose(executor, booking, UUID.randomUUID().toString(), "EXTRA_WORK", ITEMS).andExpect(status().isCreated());
        call("GET", customerPath(booking), customer, null).andExpect(status().isOk()).andExpect(jsonPath("$.estimates.length()").value(1));
        call("GET", customerPath(booking), otherCustomer, null).andExpect(status().isNotFound());
        call("GET", executorPath(booking), executor, null).andExpect(status().isOk());
        call("GET", executorPath(booking), plain, null).andExpect(status().isNotFound());
        call("GET", partnerPath(booking), owner, null).andExpect(status().isOk());
        call("GET", "/api/v1/partner/partners/" + partnerA + "/home-services/orders/" + booking + "/estimates", stranger, null).andExpect(status().isNotFound());
        call("GET", adminPath(booking), ops, null).andExpect(status().isOk());
        call("GET", adminPath(booking), catalogOnly, null).andExpect(status().isForbidden());
        call("GET", adminPath(booking), plain, null).andExpect(status().isForbidden());
        assertThat(db.queryForObject("select count(*) from platform.outbox_events where event_type = 'kunde.home_service_estimate.proposed'", Integer.class)).isEqualTo(1);

        // completed orders accept no decisions
        String id = db.queryForObject("select id::text from marketplace.home_service_estimates where booking_id = ?::uuid", String.class, booking);
        db.update("update transactions.bookings set status = 'COMPLETED' where id = ?::uuid", booking);
        decide(customer, booking, id, "ACCEPT", 0).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ESTIMATE_CLOSED"));
    }

    @Test
    void disabledProductHidesEstimates() throws Exception {
        String booking = inProgress(workOrder("estimates-order-000000000005"));
        toggles.set(UUID.fromString(executorUser), FeatureToggles.Feature.HOME_SERVICES, false, "synthetic switch-off", null);
        call("GET", executorPath(booking), executor, null).andExpect(status().isNotFound());
    }
}
