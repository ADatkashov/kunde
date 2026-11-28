package kz.kunde;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * V86 consolidates {@code home_service_disputes} (V82) into {@code support.cases} (V85). The migration is run on a throw-away database that
 * is first brought to V85 and filled with data of BOTH systems, so it proves what a clean-schema run cannot: nothing is lost, nothing is
 * duplicated, ids and audit survive, an open dispute that duplicates an open case is folded, the old tables are frozen but kept.
 * Needs a PostgreSQL role that may create databases (the CI role does). Synthetic data only.
 */
class SupportCasesConsolidationMigrationIntegrationTest {
    private static final String URL = System.getenv().getOrDefault("DB_URL", "jdbc:postgresql://localhost:5432/kunde");
    private static final String USER = System.getenv().getOrDefault("DB_USERNAME", "");
    private static final String PASSWORD = System.getenv().getOrDefault("DB_PASSWORD", "");

    private final String name = "kunde_h7_" + Long.toString(System.nanoTime(), 36);
    private JdbcTemplate admin;
    private JdbcTemplate db;
    private DriverManagerDataSource target;

    @BeforeEach
    void createDatabase() {
        admin = new JdbcTemplate(new DriverManagerDataSource(URL, USER, PASSWORD));
        admin.execute("create database " + name);
        target = new DriverManagerDataSource(URL.replaceFirst("/[^/?]+(\\?|$)", "/" + name + "$1"), USER, PASSWORD);
        db = new JdbcTemplate(target);
    }

    @AfterEach
    void dropDatabase() {
        admin.execute("drop database if exists " + name + " with (force)");
    }

    private Flyway flyway(String target) {
        return Flyway.configure().dataSource(this.target).locations("classpath:db/migration").target(target).load();
    }

    private UUID user() {
        return db.queryForObject("insert into identity.users default values returning id", UUID.class);
    }

    private UUID dispute(UUID booking, UUID venue, UUID partner, UUID opener, String kind, String text, String status, String resolution, UUID resolver, long version) {
        UUID id = UUID.randomUUID();
        db.update("""
                insert into marketplace.home_service_disputes (id, booking_id, venue_id, partner_id, opened_by, idempotency_key, kind, description, status,
                    resolution, resolution_note, resolved_by, resolved_at, version, created_at, updated_at)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, now() - interval '2 days', now() - interval '1 day')
                """, id, booking, venue, partner, opener, UUID.randomUUID(), kind, text, status, resolution,
                resolution == null ? null : "Решение " + resolution, resolver, resolution == null ? null : java.sql.Timestamp.from(java.time.Instant.now()), version);
        return id;
    }

    private void message(UUID dispute, UUID author, String role, String body) {
        db.update("insert into marketplace.home_service_dispute_messages (dispute_id, author_id, author_role, body) values (?, ?, ?, ?)", dispute, author, role, body);
    }

    private void event(UUID dispute, UUID actor, String role, String action) {
        db.update("insert into marketplace.home_service_dispute_events (dispute_id, actor_id, actor_role, action) values (?, ?, ?, ?)", dispute, actor, role, action);
    }

    private UUID openCase(UUID owner, UUID booking, UUID partner, String category, String reason, String key) {
        UUID id = db.queryForObject("""
                insert into support.cases (owner_user_id, category, message, idempotency_key, request_sha256, home_booking_id, home_partner_id, home_reason)
                values (?, ?, 'Обращение через support', ?, repeat('b', 64), ?, ?, ?) returning id
                """, UUID.class, owner, category, key, booking, partner, reason);
        db.update("insert into support.case_events (case_id, event_type, actor_user_id) values (?, 'CREATED', ?)", id, owner);
        return id;
    }

    private static String hash(String value) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void dataOfBothSystemsSurvivesWithoutLossOrDuplication() throws Exception {
        flyway("85").migrate();
        UUID customer = user(), staff = user(), admin = user(), executor = user();
        UUID partner = UUID.randomUUID();
        UUID city = db.queryForObject("insert into serviceability.cities (code, name, shard_id) values ('h7-migration', 'Synthetic', 'shard-a') returning id", UUID.class);
        UUID venue = db.queryForObject("insert into marketplace.booking_venues (slug, category, name, address_text, city_id) values ('h7-mig', 'CLEANING', 'V', 'A', ?) returning id", UUID.class, city);
        UUID b1 = UUID.randomUUID(), b2 = UUID.randomUUID(), b3 = UUID.randomUUID(), b4 = UUID.randomUUID(), b5 = UUID.randomUUID(), b6 = UUID.randomUUID();

        UUID open = dispute(b1, venue, partner, customer, "QUALITY", "Грязно 100%", "OPEN", null, null, 0);
        message(open, customer, "CUSTOMER", "Первое");
        message(open, staff, "PARTNER", "Ответ партнёра");
        event(open, customer, "CUSTOMER", "OPENED");
        event(open, customer, "CUSTOMER", "MESSAGE");
        event(open, staff, "PARTNER", "MESSAGE");
        UUID warranty = dispute(b2, venue, partner, customer, "WARRANTY", "Течёт кран", "RESOLVED", "CUSTOMER_FAVOR", admin, 1);
        message(warranty, admin, "ADMIN", "Принято");
        event(warranty, customer, "CUSTOMER", "OPENED");
        event(warranty, admin, "ADMIN", "MESSAGE");
        event(warranty, admin, "ADMIN", "RESOLVED");
        UUID noShow = dispute(b3, venue, null, customer, "NO_SHOW", "Не пришёл", "RESOLVED", "PARTNER_FAVOR", admin, 1);
        UUID partial = dispute(b6, venue, partner, customer, "INCOMPLETE_WORK", "Не закончили", "RESOLVED", "PARTIAL", admin, 1);
        UUID noAction = dispute(b6, venue, partner, customer, "OTHER", "Прочее", "RESOLVED", "NO_ACTION", admin, 1);
        // same order and reason as an already open support case: folded into it
        UUID existingQuality = openCase(customer, b4, partner, "HOME_COMPLAINT", "QUALITY", "synthetic-case-quality-1");
        UUID folded = dispute(b4, venue, partner, customer, "QUALITY", "Дубль обращения", "OPEN", null, null, 0);
        message(folded, customer, "CUSTOMER", "Сообщение из дубля");
        event(folded, customer, "CUSTOMER", "OPENED");
        event(folded, customer, "CUSTOMER", "MESSAGE");
        // an open case of ANOTHER reason in the same category must not block the migrated dispute (the old per-category index is replaced)
        UUID notDelivered = openCase(customer, b5, partner, "HOME_COMPLAINT", "SERVICE_NOT_DELIVERED", "synthetic-case-notdelivered");
        UUID otherReason = dispute(b5, venue, partner, customer, "QUALITY", "Качество", "OPEN", null, null, 0);
        // a case whose idempotency key a dispute id happens to share keeps both
        UUID clash = dispute(UUID.randomUUID(), venue, partner, customer, "OTHER", "Ключ занят", "OPEN", null, null, 0);
        db.update("insert into support.cases (owner_user_id, category, message, idempotency_key, request_sha256) values (?, 'GENERAL', 'x', ?, repeat('c', 64))",
                customer, db.queryForObject("select idempotency_key::text from marketplace.home_service_disputes where id = ?", String.class, clash));

        int disputes = db.queryForObject("select count(*) from marketplace.home_service_disputes", Integer.class);
        int disputeMessages = db.queryForObject("select count(*) from marketplace.home_service_dispute_messages", Integer.class);
        flyway("86").migrate();

        // nothing lost, nothing duplicated
        assertThat(db.queryForObject("select count(*) from support.home_dispute_map", Integer.class)).isEqualTo(disputes);
        assertThat(db.queryForList("select dispute_id from support.home_dispute_map where merged", UUID.class)).containsExactly(folded);
        assertThat(db.queryForObject("select case_id from support.home_dispute_map where dispute_id = ?", UUID.class, folded)).isEqualTo(existingQuality);
        assertThat(db.queryForObject("select count(*) from support.cases where home_booking_id is not null", Integer.class)).isEqualTo(disputes - 1 + 2);
        assertThat(db.queryForObject("select count(*) from support.cases where home_booking_id = ?", Integer.class, b4)).isEqualTo(1);
        assertThat(db.queryForObject("select count(*) from marketplace.home_service_disputes", Integer.class)).isEqualTo(disputes);
        assertThat(db.queryForObject("select count(*) from marketplace.home_service_dispute_messages", Integer.class)).isEqualTo(disputeMessages);
        assertThat(db.queryForObject("select count(*) from support.case_messages", Integer.class)).isEqualTo(disputeMessages);

        // the id is kept; owner, text, status, city, version and time follow the dispute
        var migrated = db.queryForMap("select * from support.cases where id = ?", open);
        assertThat(migrated).containsEntry("owner_user_id", customer).containsEntry("category", "HOME_COMPLAINT").containsEntry("home_reason", "QUALITY")
                .containsEntry("status", "OPEN").containsEntry("message", "Грязно 100%").containsEntry("home_city_id", city).containsEntry("home_version", 0L)
                .containsEntry("home_partner_id", partner);
        assertThat(db.queryForObject("select created_at < now() - interval '47 hours' from support.cases where id = ?", Boolean.class, open)).isTrue();
        assertThat(migrated.get("idempotency_key")).isEqualTo(db.queryForObject("select idempotency_key::text from marketplace.home_service_disputes where id = ?", String.class, open));
        // the request hash is the one Support computes, so a client replay of the old Idempotency-Key is still an idempotent replay
        assertThat(migrated.get("request_sha256")).isEqualTo(hash("HOME_COMPLAINT\n" + b1 + "\n" + partner + "\n" + "QUALITY" + "\n" + "Грязно 100%"));
        var noShowCase = db.queryForMap("select * from support.cases where id = ?", noShow);
        assertThat(noShowCase).containsEntry("home_partner_id", null).containsEntry("home_decision", "DISMISSED").containsEntry("status", "RESOLVED");
        assertThat(noShowCase.get("request_sha256")).isEqualTo(hash("HOME_COMPLAINT\n" + b3 + "\nnull\nNO_SHOW\nНе пришёл"));

        // category, reason and decision mapping
        var warrantyCase = db.queryForMap("select * from support.cases where id = ?", warranty);
        assertThat(warrantyCase).containsEntry("category", "HOME_WARRANTY").containsEntry("home_reason", "DEFECT_RETURNED").containsEntry("home_decision", "UPHELD")
                .containsEntry("home_decision_note", "Решение CUSTOMER_FAVOR").containsEntry("home_version", 1L);
        assertThat(warrantyCase.get("home_resolved_at")).isNotNull();
        assertThat(db.queryForObject("select home_decision from support.cases where id = ?", String.class, partial)).isEqualTo("PARTIAL");
        assertThat(db.queryForObject("select home_decision from support.cases where id = ?", String.class, noAction)).isEqualTo("NO_ACTION");

        // messages keep author, role, text and order; the folded dispute's message lands on the existing case
        assertThat(db.queryForList("select message from support.case_messages where case_id = ? order by created_at, id", String.class, open))
                .containsExactly("Первое", "Ответ партнёра");
        assertThat(db.queryForList("select actor_role from support.case_messages where case_id = ? order by created_at, id", String.class, open))
                .containsExactly("CUSTOMER", "PARTNER");
        assertThat(db.queryForList("select actor_user_id from support.case_messages where case_id = ? order by created_at", UUID.class, open)).containsExactly(customer, staff);
        assertThat(db.queryForList("select message from support.case_messages where case_id = ?", String.class, existingQuality)).containsExactly("Сообщение из дубля");

        // the audit trail keeps actor, role and order; a folded dispute does not add a second CREATED
        List<String> events = db.queryForList("select event_type || ':' || actor_role from support.case_events where case_id = ? order by id", String.class, open);
        assertThat(events).containsExactly("CREATED:CUSTOMER", "REPLIED:CUSTOMER", "REPLIED:PARTNER");
        assertThat(db.queryForList("select event_type || ':' || actor_role || ':' || actor_user_id from support.case_events where case_id = ? and event_type = 'RESOLVED'", String.class, warranty))
                .containsExactly("RESOLVED:ADMIN:" + admin);
        assertThat(db.queryForList("select event_type from support.case_events where case_id = ? order by id", String.class, existingQuality)).containsExactly("CREATED", "REPLIED");

        // the dispute of another reason in the same category survived next to the open support case
        assertThat(db.queryForObject("select status from support.cases where id = ?", String.class, otherReason)).isEqualTo("OPEN");
        assertThat(db.queryForObject("select status from support.cases where id = ?", String.class, notDelivered)).isEqualTo("OPEN");
        // a clashing Idempotency-Key does not drop the dispute
        assertThat(db.queryForObject("select idempotency_key from support.cases where id = ?", String.class, clash)).isEqualTo("migrated-dispute-" + clash);

        // one open case per order and reason from now on; old tables are kept but frozen
        assertThatThrownBy(() -> openCase(customer, b1, partner, "HOME_COMPLAINT", "QUALITY", "synthetic-case-duplicate"))
                .hasMessageContaining("support_home_open_reason");
        assertThatThrownBy(() -> db.update("update marketplace.home_service_disputes set description = 'x'")).hasMessageContaining("superseded by support.cases");
        assertThatThrownBy(() -> db.update("delete from marketplace.home_service_dispute_events")).hasMessageContaining("read-only");
        assertThat(flyway("86").migrate().migrationsExecuted).isZero();
    }

    @Test
    void emptyDatabaseMigratesCleanly() {
        flyway("86").migrate();
        assertThat(db.queryForObject("select count(*) from support.home_dispute_map", Integer.class)).isZero();
        assertThat(db.queryForObject("select count(*) from support.cases", Integer.class)).isZero();
    }

    @Test
    void anOrphanedParticipantStopsTheMigrationInsteadOfDroppingHistory() {
        flyway("85").migrate();
        UUID customer = user();
        UUID orphan = UUID.randomUUID();
        UUID dispute = dispute(UUID.randomUUID(), UUID.randomUUID(), null, customer, "OTHER", "x", "OPEN", null, null, 0);
        event(dispute, orphan, "ADMIN", "MESSAGE");
        assertThatThrownBy(() -> flyway("86").migrate()).isInstanceOf(FlywayException.class).hasMessageContaining("no identity.users row");
        assertThat(db.queryForObject("select count(*) from support.cases", Integer.class)).isZero();
    }
}
