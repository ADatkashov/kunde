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
 * participant replies, scoped Admin decision with audit, and that the decision never changes order status. Synthetic data; rolls back. Run alone: ./gradlew :app:test --tests 'kz.kunde.homeservices.HomeServicesCasesIntegrationTest'.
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
class HomeServicesCasesIntegrationTest {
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
        var request = switch (method) {
            case "POST" -> post(path);
            case "PUT" -> org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(path);
            default -> get(path);
        };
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

    private String customerPath(String booking) { return "/api/v1/home-services/bookings/" + booking + "/cases"; }
    private String executorPath(String booking) { return "/api/v1/executor/home-services/jobs/" + booking + "/cases"; }
    private String partnerPath(UUID partner, String booking) { return "/api/v1/partner/partners/" + partner + "/home-services/orders/" + booking + "/cases"; }
    private String adminPath(String booking) { return "/api/v1/admin/home-services/orders/" + booking + "/cases"; }

    /** Opens a case for a reason; a warranty claim is the DEFECT_RETURNED reason of the WARRANTY kind. */
    private ResultActions open(String token, String booking, String key, String reason, String text) throws Exception {
        String kind = "DEFECT_RETURNED".equals(reason) ? "WARRANTY" : "COMPLAINT";
        return http.perform(post(customerPath(booking)).header("Authorization", "Bearer " + token).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"kind\":\"" + kind + "\",\"reason\":\"" + reason + "\",\"description\":\"" + text + "\"}"));
    }

    private ResultActions reply(String path, String token, String text) throws Exception {
        return http.perform(post(path).header("Authorization", "Bearer " + token).header("Idempotency-Key", UUID.randomUUID().toString())
                .contentType(MediaType.APPLICATION_JSON).content("{\"message\":\"" + text + "\"}"));
    }

    private String key() { return UUID.randomUUID().toString(); }

    private int notified(String kind, String id) {
        return db.queryForObject("select count(*) from marketplace.home_service_notifications where kind = ? and subject_id = ?::uuid", Integer.class, kind, id);
    }

    // ---- tests

    @Test
    void onlyTheOwnerOpensAndEligibilityFollowsTheOrderStage() throws Exception {
        String booking = assignedOrder("cases-order-00000000000001");
        String key = key();

        call("POST", customerPath(booking), null, "{}").andExpect(status().isUnauthorized());
        open(otherCustomer, booking, key, "QUALITY", "Грязно").andExpect(status().isNotFound());
        open(customer, booking, key, "QUALITY", "Грязно").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ORDER_CASE_NOT_ALLOWED"));
        open(customer, booking, key, "DEFECT_RETURNED", "Течёт").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ORDER_CASE_NOT_ALLOWED"));
        open(customer, booking, key, "NO_SHOW", "Мастер не пришёл").andExpect(status().isConflict()); // slot is still in the future
        open(customer, booking, key, "OTHER", "").andExpect(status().isBadRequest());
        open(customer, booking, key, "OTHER", "x".repeat(2001)).andExpect(status().isBadRequest());
        http.perform(post(customerPath(booking)).header("Authorization", "Bearer " + customer).header("Idempotency-Key", key)
                .contentType(MediaType.APPLICATION_JSON).content("{\"kind\":\"WARRANTY\",\"reason\":\"QUALITY\",\"description\":\"x\"}")).andExpect(status().isBadRequest());

        // a slot that started long ago without the master arriving
        db.update("update transactions.bookings set starts_at = now() - interval '3 hours', ends_at = now() - interval '2 hours' where id = ?::uuid", booking);
        String noShow = JsonPath.read(body(open(customer, booking, key, "NO_SHOW", "Мастер не пришёл").andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("OPEN")).andExpect(jsonPath("$.version").value(0))), "$.id");
        call("GET", customerPath(booking) + "/" + noShow, customer, null).andExpect(jsonPath("$.history[0].eventType").value("CREATED"))
                .andExpect(jsonPath("$.history[0].actorRole").value("CUSTOMER")).andExpect(jsonPath("$.history[0].actorUserId").doesNotExist());
        db.update("update transactions.bookings set status = 'IN_PROGRESS' where id = ?::uuid", booking);
        open(customer, booking, key(), "QUALITY", "Грязно").andExpect(status().isCreated());
        completed(booking);
        open(customer, booking, key(), "DEFECT_RETURNED", "Течёт").andExpect(status().isCreated()).andExpect(jsonPath("$.kind").value("WARRANTY"));
    }

    @Test
    void repeatedOpenIsIdempotentOneOpenCasePerReasonAndThreeOpenPerOrder() throws Exception {
        String booking = completed(assignedOrder("cases-order-00000000000002"));
        String key = key();
        String first = JsonPath.read(body(open(customer, booking, key, "QUALITY", "Плохо помыли").andExpect(status().isCreated())), "$.id");
        open(customer, booking, key, "QUALITY", "Плохо помыли").andExpect(status().isOk()).andExpect(jsonPath("$.id").value(first));
        open(customer, booking, key, "QUALITY", "Другой текст").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("IDEMPOTENCY_KEY_REUSED"));
        open(customer, booking, key(), "QUALITY", "Ещё раз").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ORDER_CASE_ALREADY_OPEN"));
        assertThat(db.queryForObject("select count(*) from support.cases where home_booking_id = ?::uuid", Integer.class, booking)).isEqualTo(1);
        assertThat(notified("DISPUTE_OPENED", first)).isEqualTo(2); // partner and master, once despite the replay

        open(customer, booking, key(), "DAMAGE", "Царапина").andExpect(status().isCreated());
        open(customer, booking, key(), "CONDUCT", "Грубость").andExpect(status().isCreated());
        open(customer, booking, key(), "OTHER", "Четвёртое").andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ORDER_CASE_LIMIT_REACHED"));
        // the idempotent replay still works at the limit and after the order stage changed
        db.update("update transactions.bookings set status = 'CONFIRMED' where id = ?::uuid", booking);
        open(customer, booking, key(), "SERVICE_NOT_DELIVERED", "Не оказана").andExpect(status().isConflict()); // a new case is judged by the stage
        open(customer, booking, key, "QUALITY", "Плохо помыли").andExpect(status().isOk()).andExpect(jsonPath("$.id").value(first));
    }

    @Test
    void participantsSeeTheirOrdersAndStrangersDoNot() throws Exception {
        String booking = completed(assignedOrder("cases-order-00000000000003"));
        String id = JsonPath.read(body(open(customer, booking, key(), "INCOMPLETE_WORK", "Не закончили").andExpect(status().isCreated())), "$.id");

        call("GET", customerPath(booking) + "/" + id, customer, null).andExpect(status().isOk()).andExpect(jsonPath("$.item.reason").value("INCOMPLETE_WORK"));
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
    void repliesAreRecordedForEveryParticipantOpenOnlyAndNotifiedOnce() throws Exception {
        String booking = completed(assignedOrder("cases-order-00000000000004"));
        String id = JsonPath.read(body(open(customer, booking, key(), "UNAGREED_EXTRA_COST", "Взяли лишнее").andExpect(status().isCreated())), "$.id");
        reply(partnerPath(partnerA, booking) + "/" + id + "/replies", owner, "Проверим смету").andExpect(status().isOk()).andExpect(jsonPath("$.role").value("PARTNER"));
        reply(executorPath(booking) + "/" + id + "/replies", executor, "Работа была согласована устно").andExpect(status().isOk());
        reply(customerPath(booking) + "/" + id + "/replies", customer, "Письменного согласия не было").andExpect(status().isOk());
        reply(customerPath(booking) + "/" + id + "/replies", customer, "").andExpect(status().isBadRequest());
        reply(customerPath(booking) + "/" + id + "/replies", otherCustomer, "чужой").andExpect(status().isNotFound());
        // the same reply key repeated is a replay: one message, one notification
        String replayKey = key();
        for (int i = 0; i < 2; i++) {
            http.perform(post(adminPath(booking) + "/" + id + "/replies").header("Authorization", "Bearer " + ops).header("Idempotency-Key", replayKey)
                    .contentType(MediaType.APPLICATION_JSON).content("{\"message\":\"Запрошена смета\"}")).andExpect(status().isOk());
        }
        call("GET", adminPath(booking) + "/" + id, ops, null).andExpect(jsonPath("$.messages.length()").value(4))
                .andExpect(jsonPath("$.messages[0].role").value("PARTNER")).andExpect(jsonPath("$.messages[3].role").value("ADMIN"))
                .andExpect(jsonPath("$.history.length()").value(5)).andExpect(jsonPath("$.item.version").value(4));
        // partner, master and customer replies each reach the two other parties; the admin reply (once) reaches all three
        assertThat(notified("DISPUTE_REPLIED", id)).isEqualTo(2 + 2 + 2 + 3);
    }

    @Test
    void onlyScopedStaffDecidesWithAVersionAndMoneyAndOrderStatusAreUntouched() throws Exception {
        String booking = completed(assignedOrder("cases-order-00000000000005"));
        long version = version(booking);
        String total = db.queryForObject("select price_minor::text from transactions.bookings where id = ?::uuid", String.class, booking);
        String id = JsonPath.read(body(open(customer, booking, key(), "QUALITY", "Грязно").andExpect(status().isCreated())), "$.id");
        String decide = "{\"decision\":\"UPHELD\",\"note\":\"Фото подтверждают\",\"expectedVersion\":0}";
        String path = adminPath(booking) + "/" + id + "/decision";

        call("PUT", path, owner, decide).andExpect(status().isForbidden());
        call("PUT", path, catalogOnly, decide).andExpect(status().isForbidden());
        call("PUT", path, ops, "{\"decision\":\"UPHELD\",\"note\":\"\",\"expectedVersion\":0}").andExpect(status().isBadRequest());
        call("PUT", path, ops, "{\"decision\":\"UPHELD\",\"note\":\"Фото подтверждают\"}").andExpect(status().isBadRequest());
        call("PUT", path, ops, "{\"decision\":\"UPHELD\",\"note\":\"Фото подтверждают\",\"expectedVersion\":5}")
                .andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ORDER_CASE_VERSION_CONFLICT"));
        // a reply after the admin loaded the case makes the loaded version stale
        reply(partnerPath(partnerA, booking) + "/" + id + "/replies", owner, "Ответ партнёра").andExpect(status().isOk());
        call("PUT", path, ops, decide).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("ORDER_CASE_VERSION_CONFLICT"));
        String fresh = "{\"decision\":\"PARTIAL\",\"note\":\"Согласовано частично\",\"expectedVersion\":1}";
        call("PUT", path, ops, fresh).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("RESOLVED"))
                .andExpect(jsonPath("$.decision").value("PARTIAL")).andExpect(jsonPath("$.version").value(2));
        call("PUT", path, ops, fresh).andExpect(status().isOk()); // identical repeat is a replay
        call("PUT", path, ops, "{\"decision\":\"DISMISSED\",\"note\":\"Передумали\",\"expectedVersion\":2}").andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value("ORDER_CASE_CLOSED"));
        reply(customerPath(booking) + "/" + id + "/replies", customer, "поздно").andExpect(status().isConflict());

        assertThat(statusOf(booking)).isEqualTo("COMPLETED");
        assertThat(version(booking)).isEqualTo(version);
        assertThat(db.queryForObject("select price_minor::text from transactions.bookings where id = ?::uuid", String.class, booking)).isEqualTo(total);
        assertThat(db.queryForObject("select count(*) from support.case_events where case_id = ?::uuid and actor_user_id = ?::uuid and event_type = 'RESOLVED' and actor_role = 'ADMIN'",
                Integer.class, id, opsUser)).isEqualTo(1);
        assertThat(notified("DISPUTE_RESOLVED", id)).isEqualTo(3); // customer, partner and master once, not again on the replay

        call("GET", "/api/v1/admin/home-services/cases?status=RESOLVED", ops, null).andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(id));
        call("GET", "/api/v1/admin/home-services/cases?status=OPEN", ops, null).andExpect(jsonPath("$.length()").value(0));
        call("GET", "/api/v1/admin/home-services/cases", plain, null).andExpect(status().isForbidden());
        call("GET", "/api/v1/admin/home-services/cases", catalogOnly, null).andExpect(status().isForbidden());
    }

    @Test
    void queueFiltersAndEventsForTheNotificationCentre() throws Exception {
        String booking = completed(assignedOrder("cases-order-00000000000007"));
        String city = db.queryForObject("insert into serviceability.cities (code, name, shard_id) values ('case-test', 'Synthetic', 'shard-a') returning id::text", String.class);
        db.update("update marketplace.booking_venues set city_id = ?::uuid where id = (select venue_id from transactions.bookings where id = ?::uuid)", city, booking);
        String warranty = JsonPath.read(body(open(customer, booking, key(), "DEFECT_RETURNED", "Течёт кран 100%").andExpect(status().isCreated())), "$.id");
        open(customer, booking, key(), "QUALITY", "Грязно").andExpect(status().isCreated());

        String queue = "/api/v1/admin/home-services/cases";
        call("GET", queue, ops, null).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(2));
        call("GET", queue + "?kind=WARRANTY", ops, null).andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].id").value(warranty));
        call("GET", queue + "?reason=QUALITY", ops, null).andExpect(jsonPath("$.length()").value(1));
        call("GET", queue + "?city=" + city, ops, null).andExpect(jsonPath("$.length()").value(2));
        call("GET", queue + "?city=" + UUID.randomUUID(), ops, null).andExpect(jsonPath("$.length()").value(0));
        call("GET", queue + "?q=" + booking, ops, null).andExpect(jsonPath("$.length()").value(2));
        call("GET", queue + "?q=100%", ops, null).andExpect(jsonPath("$.length()").value(1));
        call("GET", queue + "?q=%", ops, null).andExpect(jsonPath("$.length()").value(1));
        call("GET", queue + "?from=2999-01-01T00:00:00Z", ops, null).andExpect(jsonPath("$.length()").value(0));
        call("GET", queue + "?to=2999-01-01T00:00:00Z", ops, null).andExpect(jsonPath("$.length()").value(2));
        call("GET", queue + "?kind=BOGUS", ops, null).andExpect(status().isBadRequest());
        call("GET", queue + "?status=BOGUS", ops, null).andExpect(status().isBadRequest());

        reply(partnerPath(partnerA, booking) + "/" + warranty + "/replies", owner, "Приедем").andExpect(status().isOk());
        call("PUT", adminPath(booking) + "/" + warranty + "/decision", ops, "{\"decision\":\"PARTIAL\",\"note\":\"Согласовано\",\"expectedVersion\":1}").andExpect(status().isOk());
        assertThat(db.queryForList("select event_type from platform.outbox_events where aggregate_id = ?::uuid order by occurred_at, event_id", String.class, warranty))
                .containsExactlyInAnyOrder("kunde.home_service_case.opened", "kunde.home_service_case.replied", "kunde.home_service_case.resolved");
        assertThat(db.queryForObject("select payload::text from platform.outbox_events where aggregate_id = ?::uuid and event_type like '%opened'", String.class, warranty))
                .doesNotContain("кран");
    }

    @Test
    void supersededDisputeTablesAreFrozen() {
        assertThatThrownBy(() -> db.update("insert into marketplace.home_service_dispute_messages (dispute_id, author_id, author_role, body) values (gen_random_uuid(), gen_random_uuid(), 'ADMIN', 'x')"))
                .hasMessageContaining("superseded by support.cases");
    }

    @Test
    void disabledProductHidesCases() throws Exception {
        String booking = completed(assignedOrder("cases-order-00000000000006"));
        toggles.set(UUID.fromString(executorUser), FeatureToggles.Feature.HOME_SERVICES, false, "synthetic switch-off", null);
        call("GET", executorPath(booking), executor, null).andExpect(status().isNotFound());
    }
}
