package kz.kunde.homeservices;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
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
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * H7: disputes and warranty claims about an order. Access reuses the booking scope locks of the photo contour (customer owner,
 * currently assigned master, owning partner, scoped Admin). A dispute never changes order status or money; the decision is a record.
 */
@Service
@ConditionalOnProperty(name = {"app.home-services.enabled", "app.booking.enabled"}, havingValue = "true")
class HomeServiceDisputes {
    enum Kind { QUALITY, NO_SHOW, INCOMPLETE_WORK, UNAGREED_EXTRA_COST, WARRANTY, OTHER }
    enum Resolution { CUSTOMER_FAVOR, PARTNER_FAVOR, PARTIAL, NO_ACTION }

    record Dispute(UUID id, UUID bookingId, String kind, String description, String status, String resolution,
            String resolutionNote, OffsetDateTime createdAt, OffsetDateTime resolvedAt, long version) {}
    record Message(long id, String authorRole, String body, OffsetDateTime createdAt) {}
    record Event(String actorRole, String action, OffsetDateTime occurredAt) {}
    record Detail(Dispute dispute, List<Message> messages, List<Event> history) {}
    record Created(Detail detail, boolean created) {}

    static final int MAX_OPEN_PER_ORDER = 3;
    private static final Set<String> TERMINAL = Set.of("CANCELLED", "REJECTED", "EXPIRED", "DECLINED");
    private static final String COLUMNS = "id, booking_id, kind, description, status, resolution, resolution_note, created_at, resolved_at, version";
    private static final RowMapper<Dispute> MAPPER = (rs, n) -> new Dispute(rs.getObject("id", UUID.class), rs.getObject("booking_id", UUID.class),
            rs.getString("kind"), rs.getString("description"), rs.getString("status"), rs.getString("resolution"), rs.getString("resolution_note"),
            rs.getObject("created_at", OffsetDateTime.class), rs.getObject("resolved_at", OffsetDateTime.class), rs.getLong("version"));

    private final JdbcTemplate db;
    private final HomeServiceBookingPhotos scopes;
    private final OutboxWriter outbox;
    private final HomeServiceNotifications notifications;

    HomeServiceDisputes(JdbcTemplate db, HomeServiceBookingPhotos scopes, OutboxWriter outbox, HomeServiceNotifications notifications) {
        this.db = db;
        this.scopes = scopes;
        this.outbox = outbox;
        this.notifications = notifications;
    }

    @Transactional
    Created open(Actor actor, UUID booking, UUID idempotencyKey, Kind kind, String description) {
        if (actor.role() != Role.CUSTOMER) {
            throw new ApiException(HttpStatus.FORBIDDEN, "DISPUTE_OPEN_FORBIDDEN", "Only the customer can open a dispute");
        }
        String text = description == null ? "" : description.strip();
        if (text.isEmpty() || text.length() > 2000) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "DISPUTE_DESCRIPTION_INVALID", "Description must be 1-2000 characters");
        }
        HomePhotoScope scope = scopes.lockScope(actor, booking);
        var existing = db.query("select " + COLUMNS + " from marketplace.home_service_disputes where opened_by = ? and idempotency_key = ?",
                MAPPER, actor.user(), idempotencyKey).stream().findFirst();
        if (existing.isPresent()) {
            Dispute previous = existing.get();
            if (!previous.bookingId().equals(booking) || !previous.kind().equals(kind.name()) || !previous.description().equals(text)) {
                throw new ApiException(HttpStatus.CONFLICT, "DISPUTE_IDEMPOTENCY_CONFLICT", "Use a new key for a different dispute");
            }
            return new Created(detail(previous.id(), actor, scope), false);
        }
        requireEligible(kind, scope);
        Integer open = db.queryForObject("select count(*) from marketplace.home_service_disputes where booking_id = ? and status = 'OPEN'",
                Integer.class, booking);
        if (open != null && open >= MAX_OPEN_PER_ORDER) {
            throw new ApiException(HttpStatus.CONFLICT, "DISPUTE_LIMIT_REACHED", "Too many open disputes for this order");
        }
        if (Boolean.TRUE.equals(db.queryForObject("select exists(select 1 from marketplace.home_service_disputes where booking_id = ? and kind = ? and status = 'OPEN')",
                Boolean.class, booking, kind.name()))) {
            throw new ApiException(HttpStatus.CONFLICT, "DISPUTE_ALREADY_OPEN", "A dispute of this kind is already open");
        }
        UUID id = UUID.randomUUID();
        db.update("""
                insert into marketplace.home_service_disputes (id, booking_id, venue_id, partner_id, opened_by, idempotency_key, kind, description)
                values (?, ?, ?, ?, ?, ?, ?, ?)
                """, id, booking, scope.venueId(), scope.partnerId(), actor.user(), idempotencyKey, kind.name(), text);
        event(id, actor, "OPENED");
        publish("opened", id, booking, scope, kind.name(), actor);
        notifications.toPartner(booking, "DISPUTE_OPENED", id);
        notifications.toExecutor(booking, "DISPUTE_OPENED", id);
        return new Created(detail(id, actor, scope), true);
    }

    @Transactional
    List<Dispute> forOrder(Actor actor, UUID booking) {
        scopes.lockScope(actor, booking);
        return db.query("select " + COLUMNS + " from marketplace.home_service_disputes where booking_id = ? order by created_at desc, id",
                MAPPER, booking);
    }

    /** Admin queue (platform-wide grant only): summaries without contacts. Open first, oldest first. */
    @Transactional(readOnly = true)
    List<Dispute> queue(String status, String kind, UUID city, OffsetDateTime from, OffsetDateTime to, String text, int limit, int offset) {
        var args = new ArrayList<Object>();
        var where = new StringBuilder("where true");
        if (status != null) {
            where.append(" and status = ?");
            args.add(status);
        }
        if (kind != null) {
            where.append(" and kind = ?");
            args.add(kind);
        }
        if (city != null) {
            where.append(" and venue_id in (select v.id from marketplace.booking_venues v where v.city_id = ?)");
            args.add(city);
        }
        if (from != null) {
            where.append(" and created_at >= ?");
            args.add(from);
        }
        if (to != null) {
            where.append(" and created_at < ?");
            args.add(to);
        }
        if (text != null && !text.isBlank()) {
            String needle = text.strip();
            where.append(" and (booking_id::text = ? or id::text = ? or description ilike ? escape '\\')");
            args.add(needle);
            args.add(needle);
            args.add("%" + needle.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_") + "%");
        }
        args.add(limit);
        args.add(offset);
        return db.query("select " + COLUMNS + " from marketplace.home_service_disputes " + where
                + " order by (status = 'OPEN') desc, created_at, id limit ? offset ?", MAPPER, args.toArray());
    }

    @Transactional
    Detail get(Actor actor, UUID booking, UUID dispute) {
        HomePhotoScope scope = scopes.lockScope(actor, booking);
        return detail(dispute, actor, scope, booking);
    }

    @Transactional
    Detail reply(Actor actor, UUID booking, UUID dispute, String body) {
        HomePhotoScope scope = scopes.lockScope(actor, booking);
        String text = body == null ? "" : body.strip();
        if (text.isEmpty() || text.length() > 2000) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "DISPUTE_MESSAGE_INVALID", "Message must be 1-2000 characters");
        }
        lockOpen(dispute, booking);
        db.update("insert into marketplace.home_service_dispute_messages (dispute_id, author_id, author_role, body) values (?, ?, ?, ?)",
                dispute, actor.user(), actor.role().name(), text);
        db.update("update marketplace.home_service_disputes set updated_at = now() where id = ?", dispute);
        event(dispute, actor, "MESSAGE");
        publish("replied", dispute, booking, scope, null, actor);
        if (actor.role() != Role.CUSTOMER) {
            notifications.toCustomer(booking, "DISPUTE_REPLIED", dispute);
        }
        if (actor.role() != Role.PARTNER) {
            notifications.toPartner(booking, "DISPUTE_REPLIED", dispute);
        }
        if (actor.role() != Role.EXECUTOR) {
            notifications.toExecutor(booking, "DISPUTE_REPLIED", dispute);
        }
        return detail(dispute, actor, scope, booking);
    }

    @Transactional
    Detail resolve(Actor actor, UUID booking, UUID dispute, Resolution resolution, String note, long expectedVersion) {
        if (actor.role() != Role.ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "DISPUTE_RESOLVE_FORBIDDEN", "Only staff can resolve a dispute");
        }
        HomePhotoScope scope = scopes.lockScope(actor, booking);
        String text = note == null ? "" : note.strip();
        if (text.length() < 3 || text.length() > 2000) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "DISPUTE_NOTE_INVALID", "Decision note must be 3-2000 characters");
        }
        var row = db.query("select status, version from marketplace.home_service_disputes where id = ? and booking_id = ? for update",
                (rs, n) -> new Object[] {rs.getString(1), rs.getLong(2)}, dispute, booking).stream().findFirst().orElseThrow(HomeServiceDisputes::notFound);
        if (!"OPEN".equals(row[0])) {
            throw new ApiException(HttpStatus.CONFLICT, "DISPUTE_RESOLVED", "The dispute is already resolved");
        }
        if ((long) row[1] != expectedVersion) {
            throw new ApiException(HttpStatus.CONFLICT, "DISPUTE_VERSION_CONFLICT", "Reload the dispute before deciding");
        }
        db.update("""
                update marketplace.home_service_disputes
                set status = 'RESOLVED', resolution = ?, resolution_note = ?, resolved_by = ?, resolved_at = now(), updated_at = now(), version = version + 1
                where id = ?
                """, resolution.name(), text, actor.user(), dispute);
        event(dispute, actor, "RESOLVED");
        publish("resolved", dispute, booking, scope, null, actor);
        notifications.toCustomer(booking, "DISPUTE_RESOLVED", dispute);
        notifications.toPartner(booking, "DISPUTE_RESOLVED", dispute);
        notifications.toExecutor(booking, "DISPUTE_RESOLVED", dispute);
        return detail(dispute, actor, scope, booking);
    }

    private void requireEligible(Kind kind, HomePhotoScope scope) {
        String status = scope.status();
        boolean allowed = switch (kind) {
            case NO_SHOW -> "CONFIRMED".equals(status) && scope.startsAt() != null && scope.startsAt().isBefore(OffsetDateTime.now().minusMinutes(15));
            case QUALITY, INCOMPLETE_WORK, UNAGREED_EXTRA_COST -> "IN_PROGRESS".equals(status) || "COMPLETED".equals(status);
            case WARRANTY -> "COMPLETED".equals(status);
            case OTHER -> !TERMINAL.contains(status);
        };
        if (!allowed) {
            throw new ApiException(HttpStatus.CONFLICT, "DISPUTE_NOT_ALLOWED", "This kind of dispute is unavailable at the current order stage");
        }
    }

    private void lockOpen(UUID dispute, UUID booking) {
        String status = db.query("select status from marketplace.home_service_disputes where id = ? and booking_id = ? for update",
                (rs, n) -> rs.getString(1), dispute, booking).stream().findFirst().orElseThrow(HomeServiceDisputes::notFound);
        if (!"OPEN".equals(status)) {
            throw new ApiException(HttpStatus.CONFLICT, "DISPUTE_RESOLVED", "The dispute is already resolved");
        }
    }

    private Detail detail(UUID dispute, Actor actor, HomePhotoScope scope) {
        return detail(dispute, actor, scope, null);
    }

    private Detail detail(UUID dispute, Actor actor, HomePhotoScope scope, UUID booking) {
        var found = db.query("select " + COLUMNS + " from marketplace.home_service_disputes where id = ? and (?::uuid is null or booking_id = ?)",
                MAPPER, dispute, booking, booking).stream().findFirst().orElseThrow(HomeServiceDisputes::notFound);
        var messages = db.query("select id, author_role, body, created_at from marketplace.home_service_dispute_messages where dispute_id = ? order by id",
                (rs, n) -> new Message(rs.getLong(1), rs.getString(2), rs.getString(3), rs.getObject(4, OffsetDateTime.class)), dispute);
        var history = db.query("select actor_role, action, occurred_at from marketplace.home_service_dispute_events where dispute_id = ? order by id",
                (rs, n) -> new Event(rs.getString(1), rs.getString(2), rs.getObject(3, OffsetDateTime.class)), dispute);
        return new Detail(found, messages, history);
    }

    /** Past-tense facts for the future notification centre (H5). Ids and enums only, no free text or contacts. */
    private void publish(String fact, UUID dispute, UUID booking, HomePhotoScope scope, String kind, Actor actor) {
        var payload = new java.util.LinkedHashMap<String, Object>();
        payload.put("disputeId", dispute);
        payload.put("bookingId", booking);
        payload.put("actorRole", actor.role().name());
        if (kind != null) {
            payload.put("kind", kind);
        }
        outbox.append(new DomainEvent("kunde.home_service_dispute." + fact, 1, "homeservices", "HOME_SERVICE_DISPUTE", dispute,
                null, null, null, scope.cityId(), payload));
    }

    private void event(UUID dispute, Actor actor, String action) {
        db.update("insert into marketplace.home_service_dispute_events (dispute_id, actor_id, actor_role, action) values (?, ?, ?, ?)",
                dispute, actor.user(), actor.role().name(), action);
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "DISPUTE_NOT_FOUND", "Dispute not found");
    }
}
