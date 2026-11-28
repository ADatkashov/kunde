package kz.kunde.homeservices;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

/**
 * Visits of Home Services bookings over HTTP against PostgreSQL: the master reports the way and the work in order, only the master
 * of the booking may do it, and the customer reads the progress of their own booking only. Synthetic data; the test rolls back.
 */
@Transactional
@SpringBootTest(properties = {
        "app.environment=test",
        "app.identity.consumer-enabled=true",
        "app.food.enabled=true",
        "app.booking.enabled=true",
        "app.home-services.enabled=true",
        "app.home-services.photos.enabled=true",
        "app.home-services.photos.endpoint=http://127.0.0.1:9000",
        "app.home-services.photos.bucket=synthetic-private-photos",
        "app.auth.phone.enabled=true",
        "app.auth.phone.secret=synthetic-test-secret-synthetic-test-secret",
        "app.auth.phone.dev-otp.enabled=true",
        "app.auth.phone.dev-otp.skip-throttle=true",
        "app.auth.phone.dev-otp.allowed-phones=+77000000002,+77000000003,+77000000431,+77000000432,+77000000433,+77000000434",
        "app.security.rate-limit.requests=100000",
        "app.security.authenticated-rate-limit.requests=100000"
})
@AutoConfigureMockMvc
class HomeServicesVisitApiIntegrationTest {
    @Autowired MockMvc http;
    @Autowired JdbcTemplate db;
    @Autowired PhoneAuthProperties auth;
    @Autowired Environment env;
    @Autowired FeatureToggles toggles;
    @MockitoBean HomeServicePhotoStorage photoStorage;

    String owner;      // partner A owner (+77000000002), owns the cleaning venue
    String stranger;   // partner B owner (+77000000003)
    String customer;   // +77000000433
    String staff;      // +77000000431 with HOME_SERVICES_CATALOG
    String noGrant;    // +77000000432, a plain account
    String executor;   // +77000000434, linked to a master of the cleaning venue
    String executorUser;
    UUID partnerA;
    UUID partnerB;
    String service;
    String otherService;

    @BeforeEach
    void seed() throws Exception {
        toggles.invalidate();
        db.update("DELETE FROM identity.otp_challenges WHERE phone_e164 IN ('+77000000002','+77000000003','+77000000431','+77000000432','+77000000433','+77000000434')");
        for (String file : new String[] {"food/demo-catalog.json", "food/partner-demo-catalog.json", "food/flowers-demo-catalog.json"}) {
            try (var in = new ClassPathResource(file).getInputStream()) { new FoodDemoSeeder(db).seed(new ObjectMapper().readTree(in)); }
        }
        for (String file : new String[] {"booking/demo-venues.json", "booking/partner-demo-venues.json"}) {
            try (var in = new ClassPathResource(file).getInputStream()) { new BookingDemoSeeder(db).seed(new ObjectMapper().readTree(in)); }
        }
        partnerA = new PartnerOpsDemoSeeder(db, auth, env).seed();
        owner = login("+77000000002");
        stranger = login("+77000000003");
        customer = login("+77000000433");
        partnerB = db.queryForObject("select id from marketplace.partners where display_name = 'Демо-партнёр Б (синтетика)'", UUID.class);
        db.update("update marketplace.booking_venues set partner_id = ? where slug = 'home-clean-demo'", partnerA);
        service = db.queryForObject("select s.id::text from marketplace.booking_services s join marketplace.booking_venues v on v.id = s.venue_id "
                + "where v.slug = 'home-clean-demo' and s.name = 'Генеральная уборка'", String.class);
        otherService = db.queryForObject("select s.id::text from marketplace.booking_services s join marketplace.booking_venues v on v.id = s.venue_id "
                + "where v.slug = 'home-clean-demo' and s.name = 'Поддерживающая уборка'", String.class);
        staff = adminWith(loginBody("+77000000431"), "HOME_SERVICES_CATALOG");
        noGrant = login("+77000000432");
        String executorLogin = loginBody("+77000000434");
        executor = JsonPath.read(executorLogin, "$.accessToken");
        executorUser = subject(executorLogin);
    }

    @AfterEach
    void tearDown() {
        toggles.invalidate();
    }

    @Test
    void orderOwnerCanUploadReadAndDeletePrivatePhotosAndRetrySafely() throws Exception {
        String path = "/api/v1/home-services/bookings/" + confirmedBooking() + "/photos";
        String key = UUID.randomUUID().toString();
        var image = new java.io.ByteArrayOutputStream();
        var pixels = new java.awt.image.BufferedImage(160, 160, java.awt.image.BufferedImage.TYPE_INT_RGB);
        var random = new java.util.Random(271);
        for (int y = 0; y < pixels.getHeight(); y++) {
            for (int x = 0; x < pixels.getWidth(); x++) {
                pixels.setRGB(x, y, random.nextInt());
            }
        }
        javax.imageio.ImageIO.write(pixels, "png", image);
        byte[] png = image.toByteArray();
        assertThat(png.length).isGreaterThan(65_536);

        http.perform(get(path)).andExpect(status().isUnauthorized());
        http.perform(post(path).servletPath(path).contentType("image/png").content(png).header("Authorization", "Bearer " + stranger)
                .header("Idempotency-Key", key)).andExpect(status().isNotFound());
        var upload = post(path).servletPath(path).contentType("image/png").content(png).header("Authorization", "Bearer " + customer)
                .header("Idempotency-Key", key);
        String photoId = JsonPath.read(body(http.perform(upload).andExpect(status().isOk())
                .andExpect(jsonPath("$.purpose").value("PROBLEM")).andExpect(jsonPath("$.height").value(160))), "$.id");
        http.perform(upload).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(photoId));
        verify(photoStorage, times(1)).putReserved(anyString(), any());

        String objectKey = HomeServicePhotoStorage.key(UUID.fromString(photoId), "image/png");
        when(photoStorage.signedRead(objectKey)).thenReturn(java.net.URI.create("https://storage.example.test/signed"));
        call("GET", path + "/" + photoId, stranger, null).andExpect(status().isNotFound());
        call("GET", path + "/" + photoId, customer, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.expiresInSeconds").value(180));
        http.perform(delete(path + "/" + photoId).header("Authorization", "Bearer " + customer))
                .andExpect(status().isNoContent());
        call("GET", path + "/" + photoId, customer, null).andExpect(status().isNotFound());
        call("GET", path, customer, null).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        assertThat(db.queryForList("select action from marketplace.home_service_photo_events where photo_id = ?::uuid order by id",
                String.class, photoId)).containsExactly("UPLOAD", "DELETE");
    }

    @Test
    void reportAccessFollowsTheCurrentAssignmentAndPartnerOrganization() throws Exception {
        String booking = confirmedBooking();
        String executorPath = "/api/v1/executor/home-services/jobs/" + booking + "/photos";
        String customerPath = "/api/v1/home-services/bookings/" + booking + "/photos";
        String partnerPath = "/api/v1/partner/partners/" + partnerA + "/home-services/orders/" + booking + "/photos";
        String otherPartnerPath = "/api/v1/partner/partners/" + partnerB + "/home-services/orders/" + booking + "/photos";
        var image = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", image);
        byte[] bytes = image.toByteArray();

        uploadReport(executorPath, "BEFORE", bytes).andExpect(status().isConflict());
        stage(booking, "EN_ROUTE", "15", executor).andExpect(status().isOk());
        stage(booking, "ARRIVED", null, executor).andExpect(status().isOk());
        uploadReport(executorPath, "AFTER", bytes).andExpect(status().isConflict());
        String photo = JsonPath.read(body(uploadReport(executorPath, "BEFORE", bytes).andExpect(status().isOk())), "$.id");
        call("GET", customerPath, customer, null).andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(photo));
        call("GET", partnerPath, owner, null).andExpect(status().isOk()).andExpect(jsonPath("$[0].purpose").value("BEFORE"));
        call("GET", otherPartnerPath, stranger, null).andExpect(status().isNotFound());

        String adminPath = "/api/v1/admin/home-services/orders/" + booking + "/photos";
        UUID admin = UUID.fromString(com.nimbusds.jwt.SignedJWT.parse(staff).getJWTClaimsSet().getSubject());
        call("GET", adminPath, staff, null).andExpect(status().isForbidden());
        UUID city = db.queryForObject("insert into serviceability.cities (code, name) values ('h11-city', 'H11 synthetic') returning id", UUID.class);
        db.update("update marketplace.booking_venues set city_id = ? where id = ?::uuid", city, venueId());
        db.update("insert into identity.admin_roles (code) values ('h11-photo-operator')");
        db.update("insert into identity.admin_role_permissions (role_code, permission) values ('h11-photo-operator', 'HOME_SERVICES_OPERATIONS')");
        UUID assignment = db.queryForObject("""
                insert into identity.admin_role_assignments
                    (user_id, role_code, product_code, region_code, organization_id, resource_id, assigned_by)
                values (?, 'h11-photo-operator', 'HOME_SERVICES', 'WRONG_CITY', ?, ?::uuid, ?) returning id
                """, UUID.class, admin, partnerA, booking, admin);
        call("GET", adminPath, staff, null).andExpect(status().isForbidden());
        db.update("update identity.admin_role_assignments set region_code = 'H11-CITY' where id = ?", assignment);
        call("GET", adminPath, staff, null).andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(photo));
        db.update("update identity.admin_role_assignments set revoked_at = now(), revoked_by = ? where id = ?", admin, assignment);
        call("GET", adminPath, staff, null).andExpect(status().isForbidden());

        long version = db.queryForObject("select version from transactions.bookings where id = ?::uuid", Long.class, booking);
        call("POST", "/api/v1/executor/home-services/jobs/" + booking + "/decline", executor,
                "{\"expectedVersion\":" + version + ",\"reason\":\"Synthetic decline\"}").andExpect(status().isNoContent());
        call("GET", executorPath, executor, null).andExpect(status().isNotFound());
        call("GET", executorPath + "/" + photo, executor, null).andExpect(status().isNotFound());
        call("GET", partnerPath, owner, null).andExpect(status().isOk());
    }

    @Test
    void galleryAndReviewPhotosRequireIndependentModerationAndSubjectAccess() throws Exception {
        String booking = confirmedBooking();
        String offer = db.queryForObject("""
                insert into marketplace.home_service_offers (service_id, definition_code, pricing_model, status)
                select ?::uuid, code, 'FIXED', 'PUBLISHED' from marketplace.home_service_definitions order by code limit 1
                returning id::text
                """, String.class, service);
        db.update("update transactions.bookings set status = 'COMPLETED' where id = ?::uuid", booking);
        String review = JsonPath.read(body(call("POST", "/api/v1/home-services/bookings/" + booking + "/review",
                customer, "{\"rating\":5}").andExpect(status().isCreated())), "$.id");
        var image = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", image);
        byte[] bytes = image.toByteArray();

        String partnerGallery = "/api/v1/partner/partners/" + partnerA + "/home-services/offers/" + offer + "/photos";
        String otherGallery = "/api/v1/partner/partners/" + partnerB + "/home-services/offers/" + offer + "/photos";
        String catalogue = "/api/v1/home-services/offers/" + offer + "/photos";
        uploadPhoto(otherGallery, stranger, bytes).andExpect(status().isNotFound());
        String galleryPhoto = JsonPath.read(body(uploadPhoto(partnerGallery, owner, bytes).andExpect(status().isOk())
                .andExpect(jsonPath("$.moderation").value("PENDING"))), "$.id");
        call("GET", catalogue, customer, null).andExpect(status().isOk()).andExpect(jsonPath("$.length()").value(0));
        call("GET", catalogue + "/" + galleryPhoto, customer, null).andExpect(status().isNotFound());
        String galleryDecision = "/api/v1/admin/home-services/offers/" + offer + "/photos/" + galleryPhoto + "/moderation";
        decidePhoto(galleryDecision, "PUBLISHED").andExpect(status().isNoContent());
        call("GET", catalogue, customer, null).andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(galleryPhoto));
        decidePhoto(galleryDecision, "HIDDEN").andExpect(status().isNoContent());
        call("GET", catalogue + "/" + galleryPhoto, customer, null).andExpect(status().isNotFound());

        String ownReview = "/api/v1/home-services/my-reviews/" + review + "/photos";
        String publicReview = "/api/v1/home-services/reviews/" + review + "/photos";
        uploadPhoto(ownReview, stranger, bytes).andExpect(status().isNotFound());
        String reviewPhoto = JsonPath.read(body(uploadPhoto(ownReview, customer, bytes).andExpect(status().isOk())), "$.id");
        String reviewDecision = "/api/v1/admin/home-services/reviews/" + review + "/photos/" + reviewPhoto + "/moderation";
        decidePhoto(reviewDecision, "PUBLISHED").andExpect(status().isForbidden());
        String adminId = com.nimbusds.jwt.SignedJWT.parse(staff).getJWTClaimsSet().getSubject();
        db.update("insert into identity.admin_grants (user_id, permission, reason) values (?::uuid, 'HOME_SERVICES_OPERATIONS', 'synthetic')", adminId);
        decidePhoto(reviewDecision, "PUBLISHED").andExpect(status().isNoContent());
        call("GET", publicReview, stranger, null).andExpect(status().isOk()).andExpect(jsonPath("$[0].id").value(reviewPhoto));
        db.update("update marketplace.home_service_reviews set status = 'HIDDEN' where id = ?::uuid", review);
        call("GET", publicReview + "/" + reviewPhoto, stranger, null).andExpect(status().isNotFound());
        http.perform(delete(ownReview + "/" + reviewPhoto).header("Authorization", "Bearer " + customer))
                .andExpect(status().isNoContent());
    }

    private ResultActions uploadPhoto(String path, String actor, byte[] bytes) throws Exception {
        return http.perform(post(path).servletPath(path).contentType("image/png").content(bytes)
                .header("Authorization", "Bearer " + actor).header("Idempotency-Key", UUID.randomUUID().toString()));
    }

    private ResultActions decidePhoto(String path, String decision) throws Exception {
        return http.perform(put(path).param("decision", decision).header("Authorization", "Bearer " + staff));
    }

    private ResultActions uploadReport(String path, String purpose, byte[] bytes) throws Exception {
        return http.perform(post(path).servletPath(path).param("purpose", purpose).contentType("image/png").content(bytes)
                .header("Authorization", "Bearer " + executor).header("Idempotency-Key", UUID.randomUUID().toString()));
    }

    @Test
    void homeServiceCaseSharesSupportHistoryAndPreservesTheOrder() throws Exception {
        String order = confirmedBooking();
        String customerCases = "/api/v1/home-services/bookings/" + order + "/cases";
        String executorCases = "/api/v1/executor/home-services/jobs/" + order + "/cases";
        String partnerCases = "/api/v1/partner/partners/" + partnerA + "/home-services/orders/" + order + "/cases";
        String otherPartner = "/api/v1/partner/partners/" + partnerB + "/home-services/orders/" + order + "/cases";
        String adminCases = "/api/v1/admin/home-services/orders/" + order + "/cases";
        String key = "synthetic-home-case-001";
        String complaint = """
                {"kind":"COMPLAINT","reason":"OTHER","description":"Synthetic issue"}
                """;
        String warranty = """
                {"kind":"WARRANTY","reason":"DEFECT_RETURNED","description":"Synthetic warranty request"}
                """;
        UUID assignedMaster = db.queryForObject("select master_id from transactions.bookings where id = ?::uuid", UUID.class, order);
        var before = db.queryForMap("select status, price_minor, starts_at from transactions.bookings where id = ?::uuid", order);

        openCase(customerCases, stranger, key, complaint).andExpect(status().isNotFound());
        openCase(customerCases, customer, key, warranty).andExpect(status().isConflict());
        String id = JsonPath.read(body(openCase(customerCases, customer, key, complaint).andExpect(status().isCreated())), "$.id");
        openCase(customerCases, customer, key, complaint).andExpect(status().isOk()).andExpect(jsonPath("$.id").value(id));
        openCase(customerCases, customer, "synthetic-home-case-002", complaint).andExpect(status().isConflict());
        call("GET", otherPartner + "/" + id, stranger, null).andExpect(status().isNotFound());
        call("GET", customerCases + "/" + id, stranger, null).andExpect(status().isNotFound());
        call("GET", executorCases + "/" + id, executor, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.item.description").value("Synthetic issue"));
        String partnerReply = partnerCases + "/" + id + "/replies";
        String reply = JsonPath.read(body(replyCase(partnerReply, owner, "synthetic-partner-reply-01", "We checked the order")
                .andExpect(status().isOk()).andExpect(jsonPath("$.role").value("PARTNER"))), "$.id");
        replyCase(partnerReply, owner, "synthetic-partner-reply-01", "We checked the order").andExpect(status().isOk())
                .andExpect(jsonPath("$.id").value(reply));
        replyCase(executorCases + "/" + id + "/replies", executor, "synthetic-executor-reply-01", "Photographs available")
                .andExpect(status().isOk()).andExpect(jsonPath("$.role").value("EXECUTOR"));
        var image = new java.io.ByteArrayOutputStream();
        javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(2, 2, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", image);
        String evidence = customerCases + "/" + id + "/photos";
        uploadPhoto(evidence, stranger, image.toByteArray()).andExpect(status().isNotFound());
        String photo = JsonPath.read(body(uploadPhoto(evidence, customer, image.toByteArray()).andExpect(status().isOk())
                .andExpect(jsonPath("$.moderation").value("PRIVATE"))), "$.id");
        call("GET", partnerCases + "/" + id + "/photos", owner, null).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(photo));
        call("GET", otherPartner + "/" + id + "/photos/" + photo, stranger, null).andExpect(status().isNotFound());
        call("GET", adminCases + "/" + id, staff, null).andExpect(status().isForbidden());

        String admin = com.nimbusds.jwt.SignedJWT.parse(staff).getJWTClaimsSet().getSubject();
        db.update("insert into identity.admin_grants (user_id, permission, reason) values (?::uuid, 'HOME_SERVICES_OPERATIONS', 'synthetic')", admin);
        var decision = put(adminCases + "/" + id + "/decision").header("Authorization", "Bearer " + staff)
                .contentType(MediaType.APPLICATION_JSON).content("{\"decision\":\"UPHELD\",\"note\":\"Synthetic decision\",\"expectedVersion\":2}");
        http.perform(decision).andExpect(status().isOk()).andExpect(jsonPath("$.decision").value("UPHELD"));
        http.perform(decision).andExpect(status().isOk());
        replyCase(customerCases + "/" + id + "/replies", customer, "synthetic-customer-reply-01", "Late reply")
                .andExpect(status().isConflict());
        call("GET", customerCases, customer, null).andExpect(status().isOk()).andExpect(jsonPath("$[0].unread").value(true));
        http.perform(delete(evidence + "/" + photo).header("Authorization", "Bearer " + customer))
                .andExpect(status().isConflict());
        call("GET", customerCases + "/" + id, customer, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.item.status").value("RESOLVED")).andExpect(jsonPath("$.history.length()").value(4))
                .andExpect(jsonPath("$.history[3].eventType").value("RESOLVED"));
        call("GET", customerCases, customer, null).andExpect(status().isOk()).andExpect(jsonPath("$[0].unread").value(false));
        assertThat(db.queryForMap("select status, price_minor, starts_at from transactions.bookings where id = ?::uuid", order))
                .isEqualTo(before);
        assertThat(db.queryForObject("select count(*) from support.cases where id = ?::uuid", Long.class, id)).isEqualTo(1L);

        long version = db.queryForObject("select version from transactions.bookings where id = ?::uuid", Long.class, order);
        call("POST", "/api/v1/executor/home-services/jobs/" + order + "/decline", executor,
                "{\"expectedVersion\":" + version + ",\"reason\":\"Synthetic release\"}").andExpect(status().isNoContent());
        call("GET", executorCases + "/" + id, executor, null).andExpect(status().isNotFound());
        call("GET", executorCases + "/" + id + "/photos", executor, null).andExpect(status().isNotFound());

        db.update("update transactions.bookings set status = 'COMPLETED', master_id = ? where id = ?::uuid", assignedMaster, order);
        openCase(customerCases, customer, "synthetic-home-warranty-01", warranty).andExpect(status().isCreated())
                .andExpect(jsonPath("$.kind").value("WARRANTY"));
        call("GET", "/api/v1/executor/home-services/case-orders", executor, null).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].id").value(order));
        call("GET", "/api/v1/executor/home-services/case-orders", stranger, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(0));
    }

    private ResultActions replyCase(String path, String actor, String key, String message) throws Exception {
        return http.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(
                new ObjectMapper().writeValueAsString(java.util.Map.of("message", message)))
                .header("Authorization", "Bearer " + actor).header("Idempotency-Key", key));
    }

    private ResultActions openCase(String path, String actor, String key, String json) throws Exception {
        return http.perform(post(path).contentType(MediaType.APPLICATION_JSON).content(json)
                .header("Authorization", "Bearer " + actor).header("Idempotency-Key", key));
    }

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
        var request = "POST".equals(method) ? post(path) : "PUT".equals(method) ? put(path) : get(path);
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
            String slots = body(call("GET", "/api/v1/booking/slots?venueId=" + venueId() + "&serviceId=" + service + "&date=" + date, null, null));
            if (!"[]".equals(slots)) { return slots; }
        }
        throw new IllegalStateException("no free slot in the next week");
    }

    /** A confirmed cleaning booking of the customer on a master who is linked to the executor account. */
    private String confirmedBooking() throws Exception {
        String slots = firstSlot();
        String json = "{\"venueId\":\"" + venueId() + "\",\"serviceId\":\"" + service + "\",\"masterId\":\"" + JsonPath.read(slots, "$[0].masterId")
                + "\",\"startsAt\":\"" + JsonPath.read(slots, "$[0].startsAt") + "\",\"addressText\":\"Алматы, ул. Тестовая 1\",\"areaSqm\":50}";
        String id = JsonPath.read(body(http.perform(post("/api/v1/booking/bookings").header("Authorization", "Bearer " + customer)
                .header("Idempotency-Key", "visit-booking-0000000001").contentType(MediaType.APPLICATION_JSON).content(json))
                .andExpect(status().isCreated())), "$.id");
        db.update("update transactions.bookings set status = 'CONFIRMED' where id = ?::uuid", id);
        db.update("update marketplace.booking_masters set user_id = ?::uuid where id = ?::uuid", executorUser, JsonPath.read(slots, "$[0].masterId"));
        return id;
    }

    private ResultActions stage(String booking, String stage, String eta, String token) throws Exception {
        return http.perform(put("/api/v1/executor/home-services/jobs/" + booking + "/stage").header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON).content("{\"stage\":\"" + stage + "\"" + (eta == null ? "" : ",\"etaMinutes\":" + eta) + "}"));
    }

    private ResultActions act(String booking, String action, String token) throws Exception {
        return call("POST", "/api/v1/executor/home-services/jobs/" + booking + "/" + action, token, null);
    }

    @Test
    void masterWalksTheVisitInOrderAndTheCustomerSeesIt() throws Exception {
        String booking = confirmedBooking();
        call("GET", "/api/v1/executor/home-services/jobs", executor, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.length()").value(1)).andExpect(jsonPath("$[0].id").value(booking))
                .andExpect(jsonPath("$[0].status").value("CONFIRMED")).andExpect(jsonPath("$[0].stage").doesNotExist());
        call("GET", "/api/v1/home-services/bookings/" + booking + "/visit", customer, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("CONFIRMED")).andExpect(jsonPath("$.stage").doesNotExist());

        // Order is enforced: no arrival before leaving, no start before arrival, no finish before start.
        stage(booking, "ARRIVED", null, executor).andExpect(status().isConflict()).andExpect(jsonPath("$.code").value("JOB_STATE_INVALID"));
        act(booking, "start", executor).andExpect(status().isConflict());
        act(booking, "complete", executor).andExpect(status().isConflict());

        stage(booking, "EN_ROUTE", "25", executor).andExpect(status().isOk()).andExpect(jsonPath("$.stage").value("EN_ROUTE"))
                .andExpect(jsonPath("$.etaMinutes").value(25));
        stage(booking, "EN_ROUTE", "10", executor).andExpect(status().isOk()).andExpect(jsonPath("$.etaMinutes").value(10));
        call("GET", "/api/v1/home-services/bookings/" + booking + "/visit", customer, null).andExpect(jsonPath("$.stage").value("EN_ROUTE"))
                .andExpect(jsonPath("$.etaMinutes").value(10));
        act(booking, "start", executor).andExpect(status().isConflict());

        stage(booking, "ARRIVED", null, executor).andExpect(status().isOk()).andExpect(jsonPath("$.stage").value("ARRIVED"))
                .andExpect(jsonPath("$.etaMinutes").value(0));
        stage(booking, "EN_ROUTE", "5", executor).andExpect(status().isConflict());
        act(booking, "start", executor).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("IN_PROGRESS"));
        stage(booking, "EN_ROUTE", "5", executor).andExpect(status().isConflict());
        call("POST", "/api/v1/executor/home-services/jobs/" + booking + "/decline", executor,
                "{\"expectedVersion\":1,\"reason\":\"Unavailable\"}").andExpect(status().isConflict());
        act(booking, "complete", executor).andExpect(status().isOk()).andExpect(jsonPath("$.status").value("COMPLETED"));
        call("GET", "/api/v1/executor/home-services/jobs", executor, null).andExpect(jsonPath("$.length()").value(0));

        var events = db.queryForList("select status from transactions.booking_events where booking_id = ?::uuid and actor_user_id is not null", booking);
        assertThat(events.stream().map(e -> e.get("status")).toList()).contains("IN_PROGRESS", "COMPLETED");
    }

    @Test
    void declineRemovesAssignmentAndEtaWithoutChangingBookingAndReplaysSafely() throws Exception {
        String booking = confirmedBooking();
        String original = db.queryForObject("""
                select json_build_object('venueId', venue_id, 'serviceId', service_id, 'masterId', master_id,
                    'startsAt', starts_at, 'addressText', address_text, 'areaSqm', area_sqm)::text
                from transactions.bookings where id = ?::uuid
                """, String.class, booking);
        String path = "/api/v1/executor/home-services/jobs/" + booking + "/decline";
        call("POST", path, executor, "{\"expectedVersion\":0,\"reason\":\" \"}").andExpect(status().isBadRequest());
        String request = "{\"expectedVersion\":0,\"reason\":\"Unavailable\"}";
        stage(booking, "EN_ROUTE", "25", executor).andExpect(status().isOk());
        call("POST", path, executor, request).andExpect(status().isNoContent());
        call("POST", path, executor, request).andExpect(status().isNoContent());
        call("GET", "/api/v1/executor/home-services/jobs", executor, null).andExpect(jsonPath("$.length()").value(0));
        stage(booking, "EN_ROUTE", "25", executor).andExpect(status().isNotFound());
        call("GET", "/api/v1/home-services/bookings/" + booking + "/visit", customer, null)
                .andExpect(jsonPath("$.status").value("CONFIRMED")).andExpect(jsonPath("$.assigned").value(false))
                .andExpect(jsonPath("$.etaMinutes").doesNotExist()).andExpect(jsonPath("$.stage").doesNotExist());
        assertThat(db.queryForObject("select count(*) from transactions.booking_events where booking_id = ?::uuid and actor_type = 'EXECUTOR'",
                Integer.class, booking)).isEqualTo(1);
        http.perform(post("/api/v1/booking/bookings").header("Authorization", "Bearer " + customer)
                .header("Idempotency-Key", "visit-booking-0000000001").contentType(MediaType.APPLICATION_JSON).content(original))
                .andExpect(status().isOk()).andExpect(jsonPath("$.id").value(booking));
        assertThat(db.queryForObject("select home_initial_master_id is not null and master_id is null from transactions.bookings where id = ?::uuid",
                Boolean.class, booking)).isTrue();
    }

    @Test
    void onlyTheBookingsMasterAndCustomerAreAllowed() throws Exception {
        String booking = confirmedBooking();
        // Not a master at all.
        call("GET", "/api/v1/executor/home-services/jobs", noGrant, null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("NOT_A_MASTER"));
        // Another master's job is "not found", even for a linked master.
        db.update("update marketplace.booking_masters set user_id = null where user_id = ?::uuid", executorUser);
        var other = db.queryForList("select id::text from marketplace.booking_masters where venue_id = ?::uuid and active "
                + "and id <> (select master_id from transactions.bookings where id = ?::uuid) order by id limit 1", String.class, venueId(), booking).stream().findFirst().orElse(null);
        assertThat(other).as("the demo cleaning venue has a second master").isNotNull();
        {
            db.update("update marketplace.booking_masters set user_id = ?::uuid where id = ?::uuid", executorUser, other);
            stage(booking, "EN_ROUTE", null, executor).andExpect(status().isNotFound()).andExpect(jsonPath("$.code").value("JOB_NOT_FOUND"));
        }
        // A customer sees only their own booking.
        call("GET", "/api/v1/home-services/bookings/" + booking + "/visit", stranger, null).andExpect(status().isNotFound());
        call("GET", "/api/v1/home-services/bookings/" + booking + "/visit", null, null).andExpect(status().isUnauthorized());
    }

    @Test
    void inviteCodeLinksAMasterOnce() throws Exception {
        db.update("update marketplace.booking_masters set invite_code = 'HOME-0001' where id = (select id from marketplace.booking_masters where venue_id = ?::uuid and active order by id limit 1)", venueId());
        call("POST", "/api/v1/executor/home-services/link", executor, "{\"code\":\"bad\"}").andExpect(status().isBadRequest());
        call("POST", "/api/v1/executor/home-services/link", executor, "{\"code\":\"HOME-9999\"}").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("INVITE_INVALID"));
        call("POST", "/api/v1/executor/home-services/link", executor, "{\"code\":\"home-0001\"}").andExpect(status().isNoContent());
        call("GET", "/api/v1/executor/home-services/jobs", executor, null).andExpect(status().isOk());
        call("POST", "/api/v1/executor/home-services/link", customer, "{\"code\":\"HOME-0001\"}").andExpect(status().isNotFound());
    }

    @Test
    void disabledFeatureHidesTheVisitApi() throws Exception {
        String booking = confirmedBooking();
        toggles.set(UUID.fromString(executorUser), FeatureToggles.Feature.HOME_SERVICES, false, "synthetic switch-off", null);
        call("GET", "/api/v1/executor/home-services/jobs", executor, null).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("HOME_SERVICES_DISABLED"));
        call("GET", "/api/v1/home-services/bookings/" + booking + "/visit", customer, null).andExpect(status().isNotFound());
    }
}
