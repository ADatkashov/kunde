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
 * H7: disputes and warranty claims over HTTP against PostgreSQL: who may open and read, eligibility by order stage, idempotency,
 * participant replies, scoped Admin decision with audit, and that the decision never changes order status. Synthetic data; rolls back. Run alone: ./gradlew :app:test --tests 'kz.kunde.homeservices.HomeServicesDisputesIntegrationTest'.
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
class HomeServicesDisputesIntegrationTest {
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

    private String completed(String booking) {
        db.update("update transactions.bookings set status = 'COMPLETED' where id = ?::uuid", booking);
        return booking;
    }

    /** Confirmed order of the customer; its master is linked to the synthetic executor account. */
    private String assignedOrder(String key) throws Exception {
        String booking = confirm(orderFor(customer, key));
        String master = db.queryForObject("select master_id::text from transactions.bookings where id = ?::uuid", String.class, booking);
        db.update("update marketplace.booking_masters set user_id = ?::uuid where id = ?::uuid", executorUser, master);
        return booking;
    }

    private String customerPath(String booking) { return "/api/v1/home-services/bookings/" + booking + "/disputes"; }
    private String executorPath(String booking) { return "/api/v1/executor/home-services/jobs/" + booking + "/disputes"; }
    private String partnerPath(UUID partner, String booking) { return "/api/v1/partner/partners/" + partner + "/home-services/orders/" + booking + "/disputes"; }
    private String adminPath(String booking) { return "/api/v1/admin/home-services/orders/" + booking + "/disputes"; }

    private ResultActions open(String token, String booking, String key, String kind, String text) throws Exception {
        return http.perform(post(customerPath(booking)).header("Authorization", "Bearer " + token).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"kind\":\"" + kind + "\",\"description\":\"" + text + "\"}"));
    }

    // ---- tests

    @Test
    void onlyTheOwnerOpensAndEligibilityFollowsTheOrderStage() throws Exception {
        String booking = assignedOrder("disputes-order-0000000000001");
        String key = UUID.randomUUID().toString();

        call("POST", customerPath(booking), null, "{}").andExpect(status().isUnauthorized());
        open(otherCustomer, booking, key, "QUALITY", "Грязно").andExpect(status().isNotFound());
        open(customer, booking, key, "QUALITY", "Грязно").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DISPUTE_NOT_ALLOWED"));
        open(customer, booking, key, "WARRANTY", "Течёт").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DISPUTE_NOT_ALLOWED"));
        open(customer, booking, key, "NO_SHOW", "Мастер не пришёл").andExpect(status().isConflict()); // slot is still in the future
        open(customer, booking, key, "OTHER", "").andExpect(status().isBadRequest());
        open(customer, booking, key, "OTHER", "x".repeat(2001)).andExpect(status().isBadRequest());

        // a slot that started long ago without the master arriving
        db.update("update transactions.bookings set starts_at = now() - interval '3 hours', ends_at = now() - interval '2 hours' where id = ?::uuid", booking);
        open(customer, booking, key, "NO_SHOW", "Мастер не пришёл").andExpect(status().isCreated())
                .andExpect(jsonPath("$.dispute.status").value("OPEN")).andExpect(jsonPath("$.history[0].action").value("OPENED"));
        db.update("update transactions.bookings set status = 'IN_PROGRESS' where id = ?::uuid", booking);
        open(customer, booking, UUID.randomUUID().toString(), "QUALITY", "Грязно").andExpect(status().isCreated());
        completed(booking);
        open(customer, booking, UUID.randomUUID().toString(), "WARRANTY", "Течёт").andExpect(status().isCreated());
    }

    @Test
    void repeatedOpenIsIdempotentAndOneOpenDisputePerKind() throws Exception {
        String booking = completed(assignedOrder("disputes-order-0000000000002"));
        String key = UUID.randomUUID().toString();
        String first = JsonPath.read(body(open(customer, booking, key, "QUALITY", "Плохо помыли").andExpect(status().isCreated())), "$.dispute.id");
        open(customer, booking, key, "QUALITY", "Плохо помыли").andExpect(status().isOk()).andExpect(jsonPath("$.dispute.id").value(first));
        open(customer, booking, key, "QUALITY", "Другой текст").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DISPUTE_IDEMPOTENCY_CONFLICT"));
        open(customer, booking, UUID.randomUUID().toString(), "QUALITY", "Ещё раз").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DISPUTE_ALREADY_OPEN"));
        assertThat(db.queryForObject("select count(*) from marketplace.home_service_disputes where booking_id = ?::uuid", Integer.class, booking)).isEqualTo(1);
    }

    @Test
    void participantsSeeTheirOrdersAndStrangersDoNot() throws Exception {
        String booking = completed(assignedOrder("disputes-order-0000000000003"));
        String id = JsonPath.read(body(open(customer, booking, UUID.randomUUID().toString(), "INCOMPLETE_WORK", "Не закончили").andExpect(status().isCreated())), "$.dispute.id");

        call("GET", customerPath(booking) + "/" + id, customer, null).andExpect(status().isOk()).andExpect(jsonPath("$.dispute.kind").value("INCOMPLETE_WORK"));
        call("GET", customerPath(booking), otherCustomer, null).andExpect(status().isNotFound());
        call("GET", executorPath(booking) + "/" + id, executor, null).andExpect(status().isOk());
        call("GET", executorPath(booking), plain, null).andExpect(status().isNotFound());           // not the assigned master
        call("GET", partnerPath(partnerA, booking) + "/" + id, owner, null).andExpect(status().isOk());
        call("GET", partnerPath(partnerA, booking), stranger, null).andExpect(status().isNotFound()); // another organization
        call("GET", adminPath(booking), plain, null).andExpect(status().isForbidden());
        call("GET", adminPath(booking), catalogOnly, null).andExpect(status().isForbidden());
        call("GET", adminPath(booking) + "/" + id, ops, null).andExpect(status().isOk());
        call("GET", customerPath(booking) + "/" + UUID.randomUUID(), customer, null).andExpect(status().isNotFound());

        // reassignment: the previous master loses access
        String other = masterOtherThan(booking);
        db.update("update transactions.bookings set master_id = ?::uuid where id = ?::uuid", other, booking);
        call("GET", executorPath(booking) + "/" + id, executor, null).andExpect(status().isNotFound());
    }

    @Test
    void repliesAreRecordedForEveryParticipantAndOpenOnly() throws Exception {
        String booking = completed(assignedOrder("disputes-order-0000000000004"));
        String id = JsonPath.read(body(open(customer, booking, UUID.randomUUID().toString(), "UNAGREED_EXTRA_COST", "Взяли лишнее").andExpect(status().isCreated())), "$.dispute.id");
        call("POST", partnerPath(partnerA, booking) + "/" + id + "/messages", owner, "{\"body\":\"Проверим смету\"}").andExpect(status().isOk());
        call("POST", executorPath(booking) + "/" + id + "/messages", executor, "{\"body\":\"Работа была согласована устно\"}").andExpect(status().isOk());
        call("POST", customerPath(booking) + "/" + id + "/messages", customer, "{\"body\":\"Письменного согласия не было\"}").andExpect(status().isOk());
        call("POST", customerPath(booking) + "/" + id + "/messages", customer, "{\"body\":\"\"}").andExpect(status().isBadRequest());
        call("POST", customerPath(booking) + "/" + id + "/messages", otherCustomer, "{\"body\":\"чужой\"}").andExpect(status().isNotFound());
        call("POST", adminPath(booking) + "/" + id + "/messages", ops, "{\"body\":\"Запрошена смета\"}").andExpect(status().isOk())
                .andExpect(jsonPath("$.messages.length()").value(4)).andExpect(jsonPath("$.messages[0].authorRole").value("PARTNER"))
                .andExpect(jsonPath("$.messages[3].authorRole").value("ADMIN"));
    }

    @Test
    void onlyScopedStaffResolvesAndMoneyAndOrderStatusAreUntouched() throws Exception {
        String booking = completed(assignedOrder("disputes-order-0000000000005"));
        long version = version(booking);
        String total = db.queryForObject("select price_minor::text from transactions.bookings where id = ?::uuid", String.class, booking);
        String id = JsonPath.read(body(open(customer, booking, UUID.randomUUID().toString(), "QUALITY", "Грязно").andExpect(status().isCreated())), "$.dispute.id");
        String resolve = "{\"resolution\":\"CUSTOMER_FAVOR\",\"note\":\"Фото подтверждают\",\"expectedVersion\":0}";

        call("POST", adminPath(booking) + "/" + id + "/resolution", owner, resolve).andExpect(status().isForbidden());
        call("POST", adminPath(booking) + "/" + id + "/resolution", catalogOnly, resolve).andExpect(status().isForbidden());
        call("POST", adminPath(booking) + "/" + id + "/resolution", ops, "{\"resolution\":\"CUSTOMER_FAVOR\",\"note\":\"\",\"expectedVersion\":0}").andExpect(status().isBadRequest());
        call("POST", adminPath(booking) + "/" + id + "/resolution", ops, "{\"resolution\":\"CUSTOMER_FAVOR\",\"note\":\"Фото подтверждают\",\"expectedVersion\":5}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DISPUTE_VERSION_CONFLICT"));
        call("POST", adminPath(booking) + "/" + id + "/resolution", ops, resolve).andExpect(status().isOk())
                .andExpect(jsonPath("$.dispute.status").value("RESOLVED")).andExpect(jsonPath("$.dispute.resolution").value("CUSTOMER_FAVOR"))
                .andExpect(jsonPath("$.history[1].action").value("RESOLVED"));
        call("POST", adminPath(booking) + "/" + id + "/resolution", ops, resolve).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("DISPUTE_RESOLVED"));
        call("POST", customerPath(booking) + "/" + id + "/messages", customer, "{\"body\":\"поздно\"}").andExpect(status().isConflict());

        assertThat(statusOf(booking)).isEqualTo("COMPLETED");
        assertThat(version(booking)).isEqualTo(version);
        assertThat(db.queryForObject("select price_minor::text from transactions.bookings where id = ?::uuid", String.class, booking)).isEqualTo(total);
        assertThat(db.queryForObject("select count(*) from marketplace.home_service_dispute_events where dispute_id = ?::uuid and actor_id = ?::uuid and action = 'RESOLVED'",
                Integer.class, id, opsUser)).isEqualTo(1);

        call("GET", "/api/v1/admin/home-services/disputes?status=RESOLVED", ops, null).andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(id));
        call("GET", "/api/v1/admin/home-services/disputes?status=OPEN", ops, null).andExpect(jsonPath("$.length()").value(0));
        call("GET", "/api/v1/admin/home-services/disputes", plain, null).andExpect(status().isForbidden());
    }

    @Test
    void queueFiltersAndEventsForTheNotificationCentre() throws Exception {
        String booking = completed(assignedOrder("disputes-order-0000000000007"));
        String warranty = JsonPath.read(body(open(customer, booking, UUID.randomUUID().toString(), "WARRANTY", "Течёт кран 100%").andExpect(status().isCreated())), "$.dispute.id");
        open(customer, booking, UUID.randomUUID().toString(), "QUALITY", "Грязно").andExpect(status().isCreated());
        // Demo venues have no city yet (cities start empty); the filter follows the venue's placement.
        String city = db.queryForObject("insert into serviceability.cities (code, name, shard_id) values ('dispute-test', 'Synthetic', 'shard-a') returning id::text", String.class);
        db.update("update marketplace.booking_venues set city_id = ?::uuid where id = (select venue_id from transactions.bookings where id = ?::uuid)", city, booking);

        String queue = "/api/v1/admin/home-services/disputes";
        call("GET", queue, ops, null).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2));
        call("GET", queue + "?kind=WARRANTY", ops, null).andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].id").value(warranty));
        call("GET", queue + "?city=" + city, ops, null).andExpect(jsonPath("$.length()").value(2));
        call("GET", queue + "?city=" + UUID.randomUUID(), ops, null).andExpect(jsonPath("$.length()").value(0));
        call("GET", queue + "?q=" + booking, ops, null).andExpect(jsonPath("$.length()").value(2));
        call("GET", queue + "?q=100%", ops, null).andExpect(jsonPath("$.length()").value(1));
        call("GET", queue + "?q=%", ops, null).andExpect(jsonPath("$.length()").value(1));
        call("GET", queue + "?from=2999-01-01T00:00:00Z", ops, null).andExpect(jsonPath("$.length()").value(0));
        call("GET", queue + "?to=2999-01-01T00:00:00Z", ops, null).andExpect(jsonPath("$.length()").value(2));
        call("GET", queue + "?kind=BOGUS", ops, null).andExpect(status().isBadRequest());

        call("POST", partnerPath(partnerA, booking) + "/" + warranty + "/messages", owner, "{\"body\":\"Приедем\"}").andExpect(status().isOk());
        call("POST", adminPath(booking) + "/" + warranty + "/resolution", ops,
                "{\"resolution\":\"PARTIAL\",\"note\":\"Согласовано\",\"expectedVersion\":0}").andExpect(status().isOk());
        assertThat(db.queryForList("select event_type from platform.outbox_events where aggregate_id = ?::uuid order by occurred_at, event_id", String.class, warranty))
                .containsExactlyInAnyOrder("kunde.home_service_dispute.opened", "kunde.home_service_dispute.replied", "kunde.home_service_dispute.resolved");
        assertThat(db.queryForObject("select payload::text from platform.outbox_events where aggregate_id = ?::uuid and event_type like '%opened'", String.class, warranty))
                .doesNotContain("кран");
    }

    @Test
    void disabledProductHidesDisputes() throws Exception {
        String booking = completed(assignedOrder("disputes-order-0000000000006"));
        toggles.set(UUID.fromString(executorUser), FeatureToggles.Feature.HOME_SERVICES, false, "synthetic switch-off", null);
        call("GET", executorPath(booking), executor, null).andExpect(status().isNotFound());
    }
}
