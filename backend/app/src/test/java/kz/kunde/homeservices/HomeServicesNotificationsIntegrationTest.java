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
 * H5 internal notification centre over HTTP against PostgreSQL: who is notified of visit stages, estimates and disputes, read state,
 * and that nobody reads or marks another recipient's notifications. Synthetic data; rolls back. Run alone: ./gradlew :app:test --tests 'kz.kunde.homeservices.HomeServicesNotificationsIntegrationTest'.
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
class HomeServicesNotificationsIntegrationTest {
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

    private static final String MINE = "/api/v1/home-services/notifications";

    private String partnerBase() { return "/api/v1/partner/partners/" + partnerA + "/home-services/notifications"; }

    private ResultActions put(String path, String token, String json) throws Exception {
        return http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put(path).header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content(json));
    }

    @Test
    void visitStagesNotifyTheCustomerAndTheRefreshDoesNot() throws Exception {
        String booking = workOrder("notify-order-00000000000001");
        String stage = "/api/v1/executor/home-services/jobs/" + booking + "/stage";
        call("GET", MINE, customer, null).andExpect(status().isOk()).andExpect(jsonPath("$.unread").value(0)).andExpect(jsonPath("$.items.length()").value(0));

        put(stage, executor, "{\"stage\":\"EN_ROUTE\",\"etaMinutes\":15}").andExpect(status().isOk());
        put(stage, executor, "{\"stage\":\"EN_ROUTE\",\"etaMinutes\":10}").andExpect(status().isOk()); // refresh
        call("GET", MINE, customer, null).andExpect(jsonPath("$.unread").value(1)).andExpect(jsonPath("$.items[0].kind").value("VISIT_EN_ROUTE"))
                .andExpect(jsonPath("$.items[0].bookingId").value(booking)).andExpect(jsonPath("$.items[0].read").value(false));
        put(stage, executor, "{\"stage\":\"ARRIVED\"}").andExpect(status().isOk());
        call("POST", "/api/v1/executor/home-services/jobs/" + booking + "/start", executor, "{}").andExpect(status().isOk());
        call("POST", "/api/v1/executor/home-services/jobs/" + booking + "/complete", executor, "{}").andExpect(status().isOk());
        call("POST", "/api/v1/executor/home-services/jobs/" + booking + "/complete", executor, "{}").andExpect(status().isOk()); // repeat

        String kinds = body(call("GET", MINE, customer, null).andExpect(jsonPath("$.unread").value(4)));
        assertThat((List<String>) JsonPath.read(kinds, "$.items[*].kind")).containsExactlyInAnyOrder("VISIT_EN_ROUTE", "VISIT_ARRIVED", "WORK_STARTED", "ORDER_COMPLETED");
        call("GET", partnerBase(), owner, null).andExpect(jsonPath("$.items.length()").value(1)).andExpect(jsonPath("$.items[0].kind").value("ORDER_COMPLETED"));
        call("GET", MINE, executor, null).andExpect(jsonPath("$.items.length()").value(0)); // the master caused these events
    }

    @Test
    void estimatesAndCasesReachTheOtherParticipants() throws Exception {
        String booking = inProgress(workOrder("notify-order-00000000000002"));
        String estimate = JsonPath.read(body(http.perform(post("/api/v1/executor/home-services/jobs/" + booking + "/estimates").header("Authorization", "Bearer " + executor)
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"kind\":\"EXTRA_WORK\",\"reason\":\"Протечка\",\"items\":[{\"title\":\"Сифон\",\"quantity\":1,\"unitPriceMinor\":100000}]}")).andExpect(status().isCreated())), "$.estimates[0].id");
        call("GET", MINE, customer, null).andExpect(jsonPath("$.items[0].kind").value("ESTIMATE_PROPOSED")).andExpect(jsonPath("$.items[0].subjectId").value(estimate));
        call("POST", "/api/v1/home-services/bookings/" + booking + "/estimates/" + estimate + "/decision", customer, "{\"action\":\"ACCEPT\",\"expectedVersion\":0}").andExpect(status().isOk());
        call("GET", MINE, executor, null).andExpect(jsonPath("$.items[0].kind").value("ESTIMATE_ACCEPTED"));
        call("GET", partnerBase(), owner, null).andExpect(jsonPath("$.items[0].kind").value("ESTIMATE_ACCEPTED"));

        String dispute = JsonPath.read(body(http.perform(post("/api/v1/home-services/bookings/" + booking + "/cases").header("Authorization", "Bearer " + customer)
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                .content("{\"kind\":\"COMPLAINT\",\"reason\":\"QUALITY\",\"description\":\"Грязно\"}")).andExpect(status().isCreated())), "$.id");
        call("GET", MINE, executor, null).andExpect(jsonPath("$.items[0].kind").value("DISPUTE_OPENED"));
        call("GET", partnerBase(), owner, null).andExpect(jsonPath("$.items[0].kind").value("DISPUTE_OPENED"));
        int customerBefore = JsonPath.read(body(call("GET", MINE, customer, null)), "$.items.length()");
        http.perform(post("/api/v1/partner/partners/" + partnerA + "/home-services/orders/" + booking + "/cases/" + dispute + "/replies").header("Authorization", "Bearer " + owner)
                .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON).content("{\"message\":\"Проверим\"}")).andExpect(status().isOk());
        call("GET", MINE, customer, null).andExpect(jsonPath("$.items.length()").value(customerBefore + 1)).andExpect(jsonPath("$.items[0].kind").value("DISPUTE_REPLIED"));
        http.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put("/api/v1/admin/home-services/orders/" + booking + "/cases/" + dispute + "/decision")
                .header("Authorization", "Bearer " + ops).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\":\"NO_ACTION\",\"note\":\"Не подтверждено\",\"expectedVersion\":1}")).andExpect(status().isOk());
        call("GET", MINE, customer, null).andExpect(jsonPath("$.items[0].kind").value("DISPUTE_RESOLVED"));
        call("GET", MINE, executor, null).andExpect(jsonPath("$.items[0].kind").value("DISPUTE_RESOLVED"));
        call("GET", partnerBase(), owner, null).andExpect(jsonPath("$.items[0].kind").value("DISPUTE_RESOLVED"));
    }

    @Test
    void readStateIsPrivateToTheRecipient() throws Exception {
        String booking = inProgress(workOrder("notify-order-00000000000003"));
        int index = 0;
        for (String key : new String[] {"a", "b"}) {
            // two proposals in a row need a decision in between
            String id = JsonPath.read(body(http.perform(post("/api/v1/executor/home-services/jobs/" + booking + "/estimates").header("Authorization", "Bearer " + executor)
                    .header("Idempotency-Key", UUID.randomUUID().toString()).contentType(MediaType.APPLICATION_JSON)
                    .content("{\"kind\":\"EXTRA_WORK\",\"reason\":\"Работа " + key + "\",\"items\":[{\"title\":\"x\",\"quantity\":1,\"unitPriceMinor\":100}]}")).andExpect(status().isCreated())), "$.estimates[" + index++ + "].id");
            call("POST", "/api/v1/home-services/bookings/" + booking + "/estimates/" + id + "/decision", customer, "{\"action\":\"REJECT\",\"expectedVersion\":0}").andExpect(status().isOk());
        }
        String list = body(call("GET", MINE, customer, null).andExpect(jsonPath("$.unread").value(2)));
        String first = JsonPath.read(list, "$.items[0].id");

        call("POST", MINE + "/" + first + "/read", otherCustomer, "{}").andExpect(status().isNotFound());
        call("POST", MINE + "/" + first + "/read", executor, "{}").andExpect(status().isNotFound());
        call("POST", MINE + "/" + first + "/read", null, "{}").andExpect(status().isUnauthorized());
        call("POST", MINE + "/" + first + "/read", customer, "{}").andExpect(status().isNoContent());
        call("POST", MINE + "/" + first + "/read", customer, "{}").andExpect(status().isNoContent()); // idempotent
        call("GET", MINE, customer, null).andExpect(jsonPath("$.unread").value(1));
        call("POST", MINE + "/read-all", customer, "{}").andExpect(status().isNoContent());
        call("GET", MINE, customer, null).andExpect(jsonPath("$.unread").value(0)).andExpect(jsonPath("$.items.length()").value(2));
        call("GET", MINE + "?limit=1", customer, null).andExpect(jsonPath("$.items.length()").value(1));
        call("GET", MINE + "?limit=0", customer, null).andExpect(status().isBadRequest());

        // the partner side: staff only, own organization only
        String note = JsonPath.read(body(call("GET", partnerBase(), owner, null).andExpect(jsonPath("$.items.length()").value(2))), "$.items[0].id");
        call("GET", partnerBase(), stranger, null).andExpect(status().isNotFound());
        call("POST", partnerBase() + "/" + note + "/read", stranger, "{}").andExpect(status().isNotFound());
        call("POST", partnerBase() + "/" + note + "/read", owner, "{}").andExpect(status().isNoContent());
        call("GET", partnerBase(), owner, null).andExpect(jsonPath("$.unread").value(1));
        call("POST", partnerBase() + "/read-all", owner, "{}").andExpect(status().isNoContent());
        call("GET", partnerBase(), owner, null).andExpect(jsonPath("$.unread").value(0));
    }
}
