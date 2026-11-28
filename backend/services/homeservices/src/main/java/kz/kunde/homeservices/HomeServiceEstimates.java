package kz.kunde.homeservices;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.UUID;
import kz.kunde.booking.BookingService.HomePhotoScope;
import kz.kunde.homeservices.HomeServiceBookingPhotos.Actor;
import kz.kunde.homeservices.HomeServiceBookingPhotos.Role;
import kz.kunde.platform.ApiException;
import kz.kunde.platform.events.DomainEvent;
import kz.kunde.platform.events.OutboxWriter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Diagnostics, estimates and extra work. The master proposes, only the customer decides, and nothing changes the order price:
 * final price = order price + accepted proposals, all integer minor units computed here. Every call locks the order row through the
 * booking scope, so proposals and decisions of one order are serialized.
 */
@Service
@ConditionalOnProperty(name = {"app.home-services.enabled", "app.booking.enabled"}, havingValue = "true")
class HomeServiceEstimates {
    enum Kind { DIAGNOSTIC, EXTRA_WORK }

    record ItemInput(String title, int quantity, long unitPriceMinor) {}
    record Item(int position, String title, int quantity, long unitPriceMinor, long lineTotalMinor) {}
    record Estimate(UUID id, int sequence, String kind, String reason, String status, long totalMinor, List<Item> items,
            String decisionNote, OffsetDateTime createdAt, OffsetDateTime decidedAt, long version) {}
    record Summary(long basePriceMinor, long acceptedExtraMinor, long finalPriceMinor, long pendingExtraMinor) {}
    record Overview(Summary summary, List<Estimate> estimates) {}
    record Created(Overview overview, boolean created) {}

    static final int MAX_ITEMS = 20;
    static final long MAX_TOTAL = 100_000_000_000L;
    static final int MAX_PROPOSALS_PER_ORDER = 20;

    private final JdbcTemplate db;
    private final HomeServiceBookingPhotos scopes;
    private final OutboxWriter outbox;
    private final HomeServiceNotifications notifications;

    HomeServiceEstimates(JdbcTemplate db, HomeServiceBookingPhotos scopes, OutboxWriter outbox, HomeServiceNotifications notifications) {
        this.db = db;
        this.scopes = scopes;
        this.outbox = outbox;
        this.notifications = notifications;
    }

    @Transactional
    Overview overview(Actor actor, UUID booking) {
        return overview(scopes.lockScope(actor, booking), booking);
    }

    @Transactional
    Created propose(Actor actor, UUID booking, UUID key, Kind kind, String reason, List<ItemInput> items) {
        if (actor.role() != Role.EXECUTOR) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ESTIMATE_PROPOSE_FORBIDDEN", "Only the assigned master proposes an estimate");
        }
        String why = reason == null ? "" : reason.strip();
        if (why.length() < 3 || why.length() > 1000) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "ESTIMATE_REASON_INVALID", "Reason must be 3-1000 characters");
        }
        if (items == null || items.isEmpty() || items.size() > MAX_ITEMS) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "ESTIMATE_ITEMS_INVALID", "Add 1-" + MAX_ITEMS + " items");
        }
        long total = 0;
        var clean = new ArrayList<ItemInput>();
        for (ItemInput item : items) {
            String title = item.title() == null ? "" : item.title().strip();
            if (title.isEmpty() || title.length() > 200 || item.quantity() < 1 || item.quantity() > 1000
                    || item.unitPriceMinor() < 1 || item.unitPriceMinor() > 10_000_000_000L) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "ESTIMATE_ITEMS_INVALID", "Check item title, quantity and price");
            }
            try {
                total = Math.addExact(total, Math.multiplyExact((long) item.quantity(), item.unitPriceMinor()));
            } catch (ArithmeticException overflow) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "ESTIMATE_TOTAL_INVALID", "The estimate total is too large");
            }
            clean.add(new ItemInput(title, item.quantity(), item.unitPriceMinor()));
        }
        if (total > MAX_TOTAL) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "ESTIMATE_TOTAL_INVALID", "The estimate total is too large");
        }
        HomePhotoScope scope = scopes.lockScope(actor, booking);
        byte[] hash = hash(kind, why, clean);
        var previous = db.query("select id, request_sha256, booking_id from marketplace.home_service_estimates where proposed_by = ? and idempotency_key = ?",
                (rs, n) -> new Object[] {rs.getBytes(2), rs.getObject(3, UUID.class)}, actor.user(), key).stream().findFirst();
        if (previous.isPresent()) {
            if (!MessageDigest.isEqual(hash, (byte[]) previous.get()[0]) || !booking.equals(previous.get()[1])) {
                throw new ApiException(HttpStatus.CONFLICT, "ESTIMATE_IDEMPOTENCY_CONFLICT", "Use a new key for a different estimate");
            }
            return new Created(overview(scope, booking), false);
        }
        requireProposable(scope, booking);
        Integer count = db.queryForObject("select count(*) from marketplace.home_service_estimates where booking_id = ?", Integer.class, booking);
        if (count != null && count >= MAX_PROPOSALS_PER_ORDER) {
            throw new ApiException(HttpStatus.CONFLICT, "ESTIMATE_LIMIT_REACHED", "Too many proposals for this order");
        }
        if (Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from marketplace.home_service_estimates where booking_id = ? and status = 'PENDING')", Boolean.class, booking))) {
            throw new ApiException(HttpStatus.CONFLICT, "ESTIMATE_PENDING", "Wait for the customer to decide on the current proposal");
        }
        UUID id = UUID.randomUUID();
        db.update("""
                insert into marketplace.home_service_estimates
                    (id, booking_id, venue_id, partner_id, proposed_by, idempotency_key, request_sha256, sequence, kind, reason, total_minor)
                values (?, ?, ?, ?, ?, ?, ?, (select coalesce(max(sequence), 0) + 1 from marketplace.home_service_estimates where booking_id = ?), ?, ?, ?)
                """, id, booking, scope.venueId(), scope.partnerId(), actor.user(), key, hash, booking, kind.name(), why, total);
        int position = 1;
        for (ItemInput item : clean) {
            db.update("insert into marketplace.home_service_estimate_items (estimate_id, position, title, quantity, unit_price_minor, line_total_minor) values (?, ?, ?, ?, ?, ?)",
                    id, position++, item.title(), item.quantity(), item.unitPriceMinor(), item.quantity() * item.unitPriceMinor());
        }
        event(id, actor, "PROPOSED");
        publish("proposed", id, booking, scope, actor);
        notifications.toCustomer(booking, "ESTIMATE_PROPOSED", id);
        return new Created(overview(scope, booking), true);
    }

    @Transactional
    Overview withdraw(Actor actor, UUID booking, UUID estimate) {
        if (actor.role() != Role.EXECUTOR) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ESTIMATE_WITHDRAW_FORBIDDEN", "Only the assigned master withdraws a proposal");
        }
        HomePhotoScope scope = scopes.lockScope(actor, booking);
        var row = lockEstimate(estimate, booking);
        if (!"PENDING".equals(row[0])) {
            if ("WITHDRAWN".equals(row[0])) {
                return overview(scope, booking);
            }
            throw new ApiException(HttpStatus.CONFLICT, "ESTIMATE_DECIDED", "The customer has already decided");
        }
        db.update("update marketplace.home_service_estimates set status = 'WITHDRAWN', decided_by = ?, decided_at = now(), updated_at = now(), version = version + 1 where id = ?",
                actor.user(), estimate);
        event(estimate, actor, "WITHDRAWN");
        notifications.toCustomer(booking, "ESTIMATE_WITHDRAWN", estimate);
        return overview(scope, booking);
    }

    @Transactional
    Overview decide(Actor actor, UUID booking, UUID estimate, boolean accept, String note, long expectedVersion) {
        if (actor.role() != Role.CUSTOMER) {
            throw new ApiException(HttpStatus.FORBIDDEN, "ESTIMATE_DECIDE_FORBIDDEN", "Only the customer decides");
        }
        String text = note == null ? null : note.strip();
        if (text != null && text.length() > 500) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "ESTIMATE_NOTE_INVALID", "Note must be at most 500 characters");
        }
        HomePhotoScope scope = scopes.lockScope(actor, booking);
        var row = lockEstimate(estimate, booking);
        String wanted = accept ? "ACCEPTED" : "REJECTED";
        if (!"PENDING".equals(row[0])) {
            if (wanted.equals(row[0])) {
                return overview(scope, booking); // repeated decision
            }
            throw new ApiException(HttpStatus.CONFLICT, "ESTIMATE_DECIDED", "This proposal is already " + row[0].toString().toLowerCase());
        }
        if ((long) row[1] != expectedVersion) {
            throw new ApiException(HttpStatus.CONFLICT, "ESTIMATE_VERSION_CONFLICT", "Reload the proposal before deciding");
        }
        if (!"IN_PROGRESS".equals(scope.status()) && !"CONFIRMED".equals(scope.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "ESTIMATE_CLOSED", "The order no longer accepts changes");
        }
        db.update("update marketplace.home_service_estimates set status = ?, decided_by = ?, decided_at = now(), decision_note = ?, updated_at = now(), version = version + 1 where id = ?",
                wanted, actor.user(), text == null || text.isEmpty() ? null : text, estimate);
        event(estimate, actor, wanted);
        publish(accept ? "accepted" : "rejected", estimate, booking, scope, actor);
        notifications.toExecutor(booking, accept ? "ESTIMATE_ACCEPTED" : "ESTIMATE_REJECTED", estimate);
        notifications.toPartner(booking, accept ? "ESTIMATE_ACCEPTED" : "ESTIMATE_REJECTED", estimate);
        return overview(scope, booking);
    }

    private void requireProposable(HomePhotoScope scope, UUID booking) {
        boolean arrived = Boolean.TRUE.equals(db.queryForObject(
                "select exists(select 1 from marketplace.home_service_visits where booking_id = ? and stage = 'ARRIVED')", Boolean.class, booking));
        if (!("IN_PROGRESS".equals(scope.status()) || ("CONFIRMED".equals(scope.status()) && arrived))) {
            throw new ApiException(HttpStatus.CONFLICT, "ESTIMATE_NOT_ALLOWED", "An estimate can be proposed after arrival and until completion");
        }
    }

    private Object[] lockEstimate(UUID estimate, UUID booking) {
        return db.query("select status, version from marketplace.home_service_estimates where id = ? and booking_id = ? for update",
                (rs, n) -> new Object[] {rs.getString(1), rs.getLong(2)}, estimate, booking).stream().findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ESTIMATE_NOT_FOUND", "Proposal not found"));
    }

    private Overview overview(HomePhotoScope scope, UUID booking) {
        var estimates = db.query("""
                select id, sequence, kind, reason, status, total_minor, decision_note, created_at, decided_at, version
                from marketplace.home_service_estimates where booking_id = ? order by sequence
                """, (rs, n) -> new Estimate(rs.getObject(1, UUID.class), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getString(5),
                rs.getLong(6), new ArrayList<>(), rs.getString(7), rs.getObject(8, OffsetDateTime.class), rs.getObject(9, OffsetDateTime.class), rs.getLong(10)),
                booking);
        long accepted = 0;
        long pending = 0;
        var byId = new LinkedHashMap<UUID, Estimate>();
        for (Estimate e : estimates) {
            byId.put(e.id(), e);
            if ("ACCEPTED".equals(e.status())) {
                accepted += e.totalMinor();
            } else if ("PENDING".equals(e.status())) {
                pending += e.totalMinor();
            }
        }
        db.query("""
                select i.estimate_id, i.position, i.title, i.quantity, i.unit_price_minor, i.line_total_minor
                from marketplace.home_service_estimate_items i join marketplace.home_service_estimates e on e.id = i.estimate_id
                where e.booking_id = ? order by i.estimate_id, i.position
                """, rs -> {
                    byId.get(rs.getObject(1, UUID.class)).items().add(new Item(rs.getInt(2), rs.getString(3), rs.getInt(4), rs.getLong(5), rs.getLong(6)));
                }, booking);
        return new Overview(new Summary(scope.priceMinor(), accepted, scope.priceMinor() + accepted, pending), estimates);
    }

    private void publish(String fact, UUID estimate, UUID booking, HomePhotoScope scope, Actor actor) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("estimateId", estimate);
        payload.put("bookingId", booking);
        payload.put("actorRole", actor.role().name());
        outbox.append(new DomainEvent("kunde.home_service_estimate." + fact, 1, "homeservices", "HOME_SERVICE_ESTIMATE", estimate,
                null, null, null, scope.cityId(), payload));
    }

    private void event(UUID estimate, Actor actor, String action) {
        db.update("insert into marketplace.home_service_estimate_events (estimate_id, actor_id, actor_role, action) values (?, ?, ?, ?)",
                estimate, actor.user(), actor.role().name(), action);
    }

    private static byte[] hash(Kind kind, String reason, List<ItemInput> items) {
        var text = new StringBuilder(kind.name()).append('\n').append(reason);
        for (ItemInput item : items) {
            text.append('\n').append(item.title()).append('|').append(item.quantity()).append('|').append(item.unitPriceMinor());
        }
        try {
            return MessageDigest.getInstance("SHA-256").digest(text.toString().getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException(unavailable);
        }
    }
}
