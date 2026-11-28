package kz.kunde.booking;

import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import kz.kunde.platform.ApiException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * Barbershop bookings: validated against the API's own free slots, saved in PostgreSQL, protected from double booking
 * by a database exclusion constraint (per master, overlapping time) plus a per-user lock. Free cancellation until the
 * start. Confirmation is a DEV mock ({@code confirmation = DEV_MOCK}); there is no payment.
 */
@Service
@ConditionalOnProperty(name = "app.booking.enabled", havingValue = "true")
public class BookingService {
    private static final Pattern KEY = Pattern.compile("^[A-Za-z0-9_-]{16,64}$");
    private static final int MAX_UPCOMING = 5;

    public record BookRequest(@NotNull UUID venueId, @NotNull UUID serviceId, @NotNull UUID masterId,
            @NotNull OffsetDateTime startsAt, @Size(max = 300) String comment,
            @Size(max = 300) String addressText, @Min(1) @Max(1000) Integer areaSqm, @Min(0) Long expectedPriceMinor, @Size(max = 16) String paymentMethod,
            Boolean acceptsTerms, @DecimalMin("-90") @DecimalMax("90") Double latitude,
            @DecimalMin("-180") @DecimalMax("180") Double longitude, Boolean urgent) {}

    public record BookingView(String id, String venueId, String venueName, String venueAddress, String serviceName,
            int durationMinutes, String masterId, String masterName, OffsetDateTime startsAt, OffsetDateTime endsAt,
            long priceMinor, String currency, String status, String confirmation, String comment, boolean cancellable,
            OffsetDateTime createdAt, OffsetDateTime cancelledAt, String category, String addressText, Integer areaSqm,
            String cancelledBy, String cancelReason, String paymentMethod, String paymentStatus, String serviceId, boolean reschedulable,
            String bookingNumber, Integer discountPercent, Long originalPriceMinor) {}

    public record Booked(BookingView booking, boolean created) {}

    private final JdbcTemplate db;
    private final BookingSlots slots;
    private final BookingPayments payments;

    private final BookingCategories categories;

    public BookingService(JdbcTemplate db, BookingSlots slots, BookingPayments payments, BookingCategories categories) {
        this.categories = categories;
        this.db = db;
        this.slots = slots;
        this.payments = payments;
    }

    @Transactional
    public Booked book(UUID user, BookRequest request, String idempotencyKey) {
        if (idempotencyKey == null || !KEY.matcher(idempotencyKey).matches()) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "IDEMPOTENCY_KEY_INVALID",
                    "Idempotency-Key must be 16-64 characters: letters, digits, '-' or '_'");
        }
        db.query("select pg_advisory_xact_lock(hashtext('booking'), hashtext(?))",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> {}, user.toString());
        Instant start = request.startsAt().toInstant();
        var existing = db.query("select id, coalesce(home_initial_master_id, master_id), coalesce(health_initial_starts_at, home_initial_starts_at, starts_at), venue_id, service_id, category, price_minor from transactions.bookings where user_id = ? and idempotency_key = ?",
                (rs, row) -> new Object[] {rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getTimestamp(3).toInstant(),
                    rs.getObject(4, UUID.class), rs.getObject(5, UUID.class), rs.getString(6), rs.getLong(7)},
                user, idempotencyKey).stream().findFirst();
        if (existing.isPresent()) {
            var previous = existing.get();
            boolean sameHealthRequest = !"HEALTH".equals(previous[5]) || (
                    previous[3].equals(request.venueId()) && previous[4].equals(request.serviceId())
                    && previous[6].equals(request.expectedPriceMinor()) && Boolean.TRUE.equals(request.acceptsTerms())
                    && request.comment() == null && request.addressText() == null && request.areaSqm() == null
                    && payments.methodOfBooking((UUID) previous[0]).equals(payments.method(request.paymentMethod())));
            if (!previous[1].equals(request.masterId()) || !previous[2].equals(start) || !sameHealthRequest) {
                throw new ApiException(HttpStatus.CONFLICT, "IDEMPOTENCY_KEY_REUSED",
                        "Idempotency-Key was already used for a different booking");
            }
            return new Booked(view(user, (UUID) existing.get()[0]), false);
        }
        var venue = slots.venue(request.venueId());
        if ("AUTO".equals(venue.category())) {
            throw new ApiException(HttpStatus.CONFLICT, "USE_AUTO_API", "Automotive services are booked through /api/v1/auto");
        }
        boolean health = "HEALTH".equals(venue.category());
        String paymentMethod = null;
        if (health) {
            slots.requireHealthCatalog();
            if (request.comment() != null || request.addressText() != null || request.areaSqm() != null) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "DETAILS_NOT_APPLICABLE", "Health bookings accept no notes or private details");
            }
            if (!Boolean.TRUE.equals(request.acceptsTerms()) || request.expectedPriceMinor() == null) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "BOOKING_TERMS_REQUIRED", "Confirm the displayed price and booking terms");
            }
            db.queryForObject("select id from marketplace.booking_venues where id = ? for share", UUID.class, venue.id());
            db.queryForList("select id from marketplace.booking_services where id = ? and venue_id = ? for share",
                    UUID.class, request.serviceId(), venue.id());
            db.queryForList("select id from marketplace.booking_masters where id = ? and venue_id = ? for share",
                    UUID.class, request.masterId(), venue.id());
            paymentMethod = payments.method(request.paymentMethod());
        }
        var service = slots.service(request.venueId(), request.serviceId());
        boolean home = "CLEANING".equals(venue.category());
        String address = request.addressText() == null || request.addressText().isBlank() ? null : request.addressText().strip();
        Integer area = request.areaSqm();
        if (home) {
            if (address == null || address.length() < 5) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "ADDRESS_REQUIRED", "Enter the address where the service is needed");
            }
            if (service.areaBased()) {
                if (area == null || area < service.minAreaSqm() || area > service.maxAreaSqm()) {
                    throw new ApiException(HttpStatus.BAD_REQUEST, "AREA_INVALID",
                            "Area must be between " + service.minAreaSqm() + " and " + service.maxAreaSqm() + " m2");
                }
            } else if (area != null) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "AREA_NOT_APPLICABLE", "This service is not priced by area");
            }
        } else if (address != null || area != null) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "DETAILS_NOT_APPLICABLE", "Address and area apply to home services only");
        }
        // The price is always computed here; the app only previews it.
        long price = service.listPriceMinor(area);
        // A Beauty promotion (the venue's or platform-wide) active right now is applied to the list price.
        Integer discount = categories.discountPercent(venue.category(), venue.id());
        long listPrice = price;
        if (discount != null) {
            price = listPrice - Math.round(listPrice * discount / 100.0);
        }
        // Vertical surcharges (Home Services: call-out, urgent, evening) are added after the discount; a vertical may refuse here.
        price += categories.surchargeMinor(venue.category(), new BookingCategory.PricingContext(venue.id(), service.id(), price,
                request.startsAt(), venue.zone(), request.latitude(), request.longitude(), Boolean.TRUE.equals(request.urgent())));
        if ((health || (request.expectedPriceMinor() != null && ("BARBER".equals(venue.category()) || home)))
                && !java.util.Objects.equals(request.expectedPriceMinor(), price)) {
            throw new ApiException(HttpStatus.CONFLICT, "BOOKING_PRICE_CHANGED", "Reload the service and review the current price");
        }
        // Only a start time the slot list offers for this master can be booked (hours, break, grid, lead time, horizon).
        var date = start.atZone(venue.zone()).toLocalDate();
        boolean offered = slots.freeSlots(request.venueId(), request.serviceId(), request.masterId(), date).stream()
                .anyMatch(s -> s.startsAt().toInstant().equals(start));
        if (!offered) {
            throw new ApiException(HttpStatus.CONFLICT, "SLOT_UNAVAILABLE", "This time is no longer available");
        }
        Instant end = start.plusSeconds(service.durationMinutes() * 60L);
        Integer upcoming = db.queryForObject("""
                select count(*) from transactions.bookings where user_id = ? and status in ('PENDING', 'CONFIRMED') and starts_at > now()
                """, Integer.class, user);
        if (upcoming != null && upcoming >= MAX_UPCOMING) {
            throw new ApiException(HttpStatus.CONFLICT, "TOO_MANY_UPCOMING_BOOKINGS", "Too many upcoming bookings");
        }
        Integer clash = db.queryForObject("""
                select count(*) from transactions.bookings
                where user_id = ? and status in ('PENDING', 'CONFIRMED') and starts_at < ? and ends_at > ?
                """, Integer.class, user, Timestamp.from(end), Timestamp.from(start));
        if (clash != null && clash > 0) {
            throw new ApiException(HttpStatus.CONFLICT, "BOOKING_OVERLAPS_YOURS", "You already have a booking at this time");
        }
        // Shared lock: a partner changing this master's schedule (FOR UPDATE) cannot interleave with this booking.
        String master = db.queryForObject("select name from marketplace.booking_masters where id = ? for share", String.class, request.masterId());
        // Beauty salons confirm instantly (the customer sees «Запись подтверждена»); other partner venues answer requests.
        boolean partnerManaged = Boolean.TRUE.equals(db.queryForObject("select partner_id is not null from marketplace.booking_venues where id = ?",
                Boolean.class, venue.id())) && !categories.confirmsInstantly(venue.category(), venue.id());
        String comment = request.comment() == null || request.comment().isBlank() ? null : request.comment().strip();
        try {
            UUID id = db.queryForObject("""
                    insert into transactions.bookings (user_id, venue_id, service_id, master_id, venue_name, venue_address,
                        service_name, master_name, duration_minutes, starts_at, ends_at, price_minor, comment, idempotency_key,
                        category, address_text, area_sqm, status, confirmation, health_initial_starts_at, discount_percent, original_price_minor,
                        home_latitude, home_longitude)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?) returning id
                    """, UUID.class, user, venue.id(), service.id(), request.masterId(), venue.name(), venue.address(),
                    service.name(), master, service.durationMinutes(), Timestamp.from(start), Timestamp.from(end),
                    price, comment, idempotencyKey, venue.category(), address, area,
                    partnerManaged ? "PENDING" : "CONFIRMED", partnerManaged ? "PARTNER" : "DEV_MOCK",
                    health ? Timestamp.from(start) : null, discount, discount == null ? null : listPrice,
                    home ? request.latitude() : null, home ? request.longitude() : null);
            event(id, partnerManaged ? "PENDING" : "CONFIRMED", partnerManaged ? "CUSTOMER" : "SYSTEM", user, null);
            if (health) { payments.open(user, id, null, paymentMethod, price); }
            return new Booked(view(user, id), true);
        } catch (DataIntegrityViolationException conflict) {
            if (conflict.getMostSpecificCause() instanceof SQLException sql && "23P01".equals(sql.getSQLState())) {
                // Exclusion violation: another booking took (part of) this master's time between check and insert.
                throw new ApiException(HttpStatus.CONFLICT, "SLOT_TAKEN", "This time was just booked by someone else");
            }
            throw conflict;
        }
    }

    @Transactional
    public List<BookingView> list(UUID user, boolean healthOnly, int limit, int offset) {
        complete(user);
        return query(user, null, healthOnly, limit, offset);
    }

    @Transactional
    public BookingView get(UUID user, UUID id) {
        complete(user);
        return view(user, id);
    }

    public record HomePhotoScope(UUID venueId, UUID partnerId, UUID cityId, String status, java.time.OffsetDateTime startsAt, long priceMinor) {}

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public HomePhotoScope lockHomeBookingForCustomerPhotos(UUID user, UUID id) {
        return lockHomePhotoScope(id, "and b.user_id = ? for update of b", user);
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public HomePhotoScope lockHomeBookingForExecutorPhotos(UUID user, UUID id) {
        return lockHomePhotoScope(id, """
                and b.status in ('CONFIRMED', 'IN_PROGRESS', 'COMPLETED')
                and exists (select 1 from marketplace.booking_masters m
                    where m.id = b.master_id and m.venue_id = b.venue_id and m.user_id = ? and m.active for share)
                for update of b
                """, user);
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public HomePhotoScope lockHomeBookingForPartnerPhotos(UUID partner, UUID id) {
        return lockHomePhotoScope(id, "and v.partner_id = ? for update of b for share of v", partner);
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public HomePhotoScope lockHomeBookingForAdminPhotos(UUID id) {
        return lockHomePhotoScope(id, "for update of b for share of v");
    }

    public record PhotoVenue(UUID partner, UUID city) {}

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public PhotoVenue lockHomePhotoVenue(UUID venue) {
        return db.query("select partner_id, city_id from marketplace.booking_venues where id = ? and category = 'CLEANING' for share",
                (rs, n) -> new PhotoVenue(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class)), venue)
                .stream().findFirst().orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "VENUE_NOT_FOUND", "Venue not found"));
    }

    private HomePhotoScope lockHomePhotoScope(UUID id, String access, UUID... subject) {
        var args = new ArrayList<UUID>();
        args.add(id);
        args.addAll(List.of(subject));
        return db.query("""
                select b.venue_id, v.partner_id, v.city_id, b.status, b.starts_at, b.price_minor
                from transactions.bookings b join marketplace.booking_venues v on v.id = b.venue_id
                where b.id = ? and b.category = 'CLEANING'
                """ + access, (rs, n) -> new HomePhotoScope(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, UUID.class), rs.getString(4), rs.getObject(5, java.time.OffsetDateTime.class), rs.getLong(6)),
                args.toArray()).stream().findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "ORDER_NOT_FOUND", "Order not found"));
    }

    @Transactional(propagation = org.springframework.transaction.annotation.Propagation.MANDATORY)
    public void confirmHomeServiceLocation(UUID order, UUID owner, long version, double latitude, double longitude) {
        int updated = db.update("""
                update transactions.bookings set home_latitude = ?, home_longitude = ?, updated_at = now(), version = version + 1
                where id = ? and user_id = ? and category = 'CLEANING' and version = ?
                  and status = 'CONFIRMED' and master_id is null and home_latitude is null and starts_at > now()
                """, latitude, longitude, order, owner, version);
        if (updated != 1) {
            throw new ApiException(HttpStatus.CONFLICT, "LOCATION_UPDATE_UNAVAILABLE", "Reload the order before confirming its location");
        }
        event(order, "CONFIRMED", "CUSTOMER", owner, "Service location confirmed");
    }

    public record CompletedHomeJob(UUID id, UUID partnerId, String serviceName, OffsetDateTime startsAt) {}

    public List<CompletedHomeJob> completedHomeJobs(UUID executor) {
        return db.query("""
                select b.id, v.partner_id, b.service_name, b.starts_at
                from transactions.bookings b
                join marketplace.booking_venues v on v.id = b.venue_id
                join marketplace.booking_masters m on m.id = b.master_id and m.venue_id = b.venue_id
                where b.category = 'CLEANING' and b.status = 'COMPLETED' and m.user_id = ? and m.active
                order by b.starts_at desc, b.id limit 100
                """, (rs, n) -> new CompletedHomeJob(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                rs.getString(3), rs.getObject(4, OffsetDateTime.class)), executor);
    }

    /** Free cancellation until the appointment starts; afterwards it is a no-show/visit and cannot be cancelled. */
    @Transactional
    public BookingView cancel(UUID user, UUID id) {
        var row = db.query("""
                select status, starts_at > now() from transactions.bookings where id = ? and user_id = ? for update
                """, (rs, n) -> new Object[] {rs.getString(1), rs.getBoolean(2)}, id, user).stream().findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "BOOKING_NOT_FOUND", "Booking not found"));
        if (!("CONFIRMED".equals(row[0]) || "PENDING".equals(row[0])) || !(boolean) row[1]) {
            throw new ApiException(HttpStatus.CONFLICT, "BOOKING_NOT_CANCELLABLE",
                    "Only an upcoming pending or confirmed booking can be cancelled");
        }
        db.update("""
                update transactions.bookings set status = 'CANCELLED', cancelled_at = now(), cancelled_by = 'CUSTOMER',
                    updated_at = now(), version = version + 1 where id = ?
                """, id);
        event(id, "CANCELLED", "CUSTOMER", user, null);
        if (payments != null) { payments.voidHold(id, null, "CUSTOMER", user, null); }
        return view(user, id);
    }

    private record HealthMove(UUID venue, UUID service, UUID master, Instant start, int duration,
            boolean allowed, boolean partnerManaged) {}

    /** Moves an owned Health appointment on the same specialist's schedule, preserving its price and hold. */
    @Transactional
    public BookingView rescheduleHealth(UUID user, UUID id, OffsetDateTime startsAt, OffsetDateTime expectedStartsAt) {
        db.query("select pg_advisory_xact_lock(hashtext('booking'), hashtext(?))",
                (org.springframework.jdbc.core.RowCallbackHandler) rs -> {}, user.toString());
        var current = db.query("""
                select b.venue_id, b.service_id, b.master_id, b.starts_at, b.duration_minutes,
                       b.status in ('PENDING', 'CONFIRMED') and b.starts_at > now() + interval '2 hours'
                           and b.reschedule_count < 2, v.partner_id is not null
                from transactions.bookings b join marketplace.booking_venues v on v.id = b.venue_id
                where b.id = ? and b.user_id = ? and b.category = 'HEALTH' for update of b
                """, (rs, n) -> new HealthMove(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class),
                        rs.getObject(3, UUID.class), rs.getTimestamp(4).toInstant(), rs.getInt(5),
                        rs.getBoolean(6), rs.getBoolean(7)), id, user).stream().findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "BOOKING_NOT_FOUND", "Booking not found"));
        var target = startsAt.toInstant();
        if (target.equals(current.start())) { return view(user, id); }
        slots.requireHealthCatalog();
        if (!current.start().equals(expectedStartsAt.toInstant())) {
            throw new ApiException(HttpStatus.CONFLICT, "BOOKING_CHANGED", "Reload the appointment before moving it");
        }
        if (!current.allowed()) {
            throw new ApiException(HttpStatus.CONFLICT, "BOOKING_NOT_RESCHEDULABLE", "This appointment cannot be moved");
        }
        db.queryForObject("select id from marketplace.booking_venues where id = ? for share", UUID.class, current.venue());
        db.queryForObject("select id from marketplace.booking_services where id = ? for share", UUID.class, current.service());
        db.queryForObject("select id from marketplace.booking_masters where id = ? for share", UUID.class, current.master());
        var venue = slots.venue(current.venue());
        var service = slots.service(current.venue(), current.service());
        var date = target.atZone(venue.zone()).toLocalDate();
        if (service.durationMinutes() != current.duration()
                || slots.freeSlots(current.venue(), current.service(), current.master(), date, id).stream()
                        .noneMatch(slot -> slot.startsAt().toInstant().equals(target))) {
            throw new ApiException(HttpStatus.CONFLICT, "SLOT_UNAVAILABLE", "This time is not available");
        }
        var end = target.plusSeconds(current.duration() * 60L);
        if (Boolean.TRUE.equals(db.queryForObject("""
                select exists (select 1 from transactions.bookings where user_id = ? and id <> ?
                    and status in ('PENDING', 'CONFIRMED', 'CHECKED_IN', 'IN_PROGRESS') and starts_at < ? and ends_at > ?)
                """, Boolean.class, user, id, Timestamp.from(end), Timestamp.from(target)))) {
            throw new ApiException(HttpStatus.CONFLICT, "BOOKING_OVERLAPS_YOURS", "You already have a booking at this time");
        }
        try {
            db.update("""
                    update transactions.bookings set starts_at = ?, ends_at = ?, status = ?, confirmation = ?,
                        reschedule_count = reschedule_count + 1, updated_at = now(), version = version + 1 where id = ?
                    """, Timestamp.from(target), Timestamp.from(end), current.partnerManaged() ? "PENDING" : "CONFIRMED",
                    current.partnerManaged() ? "PARTNER" : "DEV_MOCK", id);
        } catch (DataIntegrityViolationException conflict) {
            if (conflict.getMostSpecificCause() instanceof SQLException sql && "23P01".equals(sql.getSQLState())) {
                throw new ApiException(HttpStatus.CONFLICT, "SLOT_TAKEN", "This time was just booked by someone else");
            }
            throw conflict;
        }
        event(id, "RESCHEDULED", "CUSTOMER", user, null);
        if (current.partnerManaged()) { event(id, "PENDING", "SYSTEM", null, "RESCHEDULED"); }
        return view(user, id);
    }

    /** Past confirmed appointments become COMPLETED (lazily, on read). */
    private void complete(UUID user) {
        completeDue("user_id = ?", user);
    }

    /** Lazy transitions on read: finished confirmed visits are COMPLETED; a request nobody answered before the start expires. */
    public void completeDue(String scope, Object arg) {
        for (UUID id : db.queryForList("select id from transactions.bookings where " + scope
                + " and status = 'CONFIRMED' and (category not in ('AUTO', 'HEALTH', 'CLEANING') or (category = 'HEALTH' and confirmation = 'DEV_MOCK')) and ends_at <= now() for update", UUID.class, arg)) {
            db.update("update transactions.bookings set status = 'COMPLETED', updated_at = now(), version = version + 1 where id = ?", id);
            event(id, "COMPLETED", "SYSTEM", null, null);
            if (payments != null) {
                Long syntheticPrice = db.queryForObject("""
                        select case when category = 'HEALTH' then price_minor end from transactions.bookings where id = ?
                        """, Long.class, id);
                if (syntheticPrice != null) { payments.capture(id, null, syntheticPrice, "SYSTEM", null); }
            }
        }
        for (UUID id : db.queryForList("select id from transactions.bookings where " + scope
                + " and status = 'PENDING' and starts_at <= now() for update", UUID.class, arg)) {
            db.update("""
                    update transactions.bookings set status = 'CANCELLED', cancelled_at = now(), cancelled_by = 'SYSTEM',
                        cancel_reason = 'NOT_ANSWERED', updated_at = now(), version = version + 1 where id = ?
                    """, id);
            event(id, "CANCELLED", "SYSTEM", null, "NOT_ANSWERED");
            if (payments != null) { payments.voidHold(id, null, "SYSTEM", null, "NOT_ANSWERED"); }
        }
    }

    public void event(UUID bookingId, String status, String actorType, UUID actor, String reason) {
        db.update("""
                insert into transactions.booking_events (booking_id, status, actor_type, actor_user_id, reason)
                values (?, ?, ?, ?, ?)
                """, bookingId, status, actorType, actor, reason);
    }

    /** Called while the caller holds the Booking row lock. */
    public void changeHomeAssignment(UUID id, UUID master, String name) {
        db.update("""
                update transactions.bookings set home_initial_master_id = coalesce(home_initial_master_id, master_id),
                    master_id = ?, master_name = ?, home_proposed_starts_at = null, home_reschedule_reason = null,
                    updated_at = now(), version = version + 1 where id = ? and category = 'CLEANING'
                """, master, name, id);
    }

    /** Checks the held booking's original time against the replacement master's calendar. */
    public void requireHomeReplacementSlot(UUID id, UUID venue, UUID service, UUID master) {
        if (master.equals(homeLastDeclinedMaster(id))) {
            throw new ApiException(HttpStatus.CONFLICT, "MASTER_UNCHANGED", "Choose a different master");
        }
        db.queryForObject("select id from marketplace.booking_venues where id = ? for share", UUID.class, venue);
        db.queryForObject("select id from marketplace.booking_masters where id = ? for share", UUID.class, master);
        if (!homeReplacementSlotAvailable(id, venue, service, master)) {
            throw new ApiException(HttpStatus.CONFLICT, "SLOT_UNAVAILABLE", "The master is unavailable at this time");
        }
    }

    public UUID homeLastDeclinedMaster(UUID id) {
        return db.query("""
                select from_master_id from transactions.booking_events
                where booking_id = ? and actor_type = 'EXECUTOR' and assignment_version is not null
                order by assignment_version desc limit 1
                """, (rs, row) -> rs.getObject(1, UUID.class), id).stream().findFirst().orElse(null);
    }

    public boolean homeReplacementSlotAvailable(UUID id, UUID venue, UUID service, UUID master) {
        var start = db.queryForObject("select starts_at from transactions.bookings where id = ?",
                OffsetDateTime.class, id);
        var date = start.atZoneSameInstant(slots.venue(venue).zone()).toLocalDate();
        try {
            return slots.freeSlots(venue, service, master, date, id).stream()
                    .anyMatch(slot -> slot.startsAt().toInstant().equals(start.toInstant()));
        } catch (ApiException unavailable) {
            if (unavailable.status() == HttpStatus.NOT_FOUND || unavailable.status() == HttpStatus.BAD_REQUEST) {
                return false;
            }
            throw unavailable;
        }
    }

    /** The surrounding transaction holds the booking row and the customer's booking lock. */
    public void moveHomeBooking(UUID id, UUID user, OffsetDateTime start, OffsetDateTime end) {
        boolean overlap = Boolean.TRUE.equals(db.queryForObject("""
                select exists (select 1 from transactions.bookings where id <> ? and user_id = ?
                    and status in ('PENDING', 'CONFIRMED', 'CHECKED_IN', 'IN_PROGRESS')
                    and starts_at < ? and ends_at > ?)
                """, Boolean.class, id, user, end, start));
        if (overlap) {
            throw new ApiException(HttpStatus.CONFLICT, "BOOKING_OVERLAPS_YOURS", "You already have a booking at this time");
        }
        try {
            db.update("""
                    update transactions.bookings set home_initial_starts_at = coalesce(home_initial_starts_at, starts_at),
                        starts_at = ?, ends_at = ?, home_proposed_starts_at = null, home_reschedule_reason = null,
                        updated_at = now(), version = version + 1 where id = ?
                    """, start, end, id);
        } catch (DataIntegrityViolationException conflict) {
            if (conflict.getMostSpecificCause() instanceof SQLException sql && "23P01".equals(sql.getSQLState())) {
                throw new ApiException(HttpStatus.CONFLICT, "SLOT_TAKEN", "This time was just booked by someone else");
            }
            throw conflict;
        }
    }

    public void requireHomeRescheduleSlot(UUID id, UUID venue, UUID service, UUID master,
            OffsetDateTime start, int durationMinutes) {
        db.queryForObject("select id from marketplace.booking_venues where id = ? for share", UUID.class, venue);
        db.queryForObject("select id from marketplace.booking_services where id = ? for share", UUID.class, service);
        if (master != null) {
            db.queryForObject("select id from marketplace.booking_masters where id = ? for share", UUID.class, master);
        }
        var date = start.atZoneSameInstant(slots.venue(venue).zone()).toLocalDate();
        if (slots.service(venue, service).durationMinutes() != durationMinutes
                || slots.freeSlots(venue, service, master, date, id).stream()
                        .noneMatch(slot -> slot.startsAt().toInstant().equals(start.toInstant()))) {
            throw new ApiException(HttpStatus.CONFLICT, "SLOT_UNAVAILABLE", "The proposed time is no longer available");
        }
    }

    public boolean repeatedAssignmentChange(UUID bookingId, long version, UUID actor, String reason) {
        return Boolean.TRUE.equals(db.queryForObject("""
                select exists (select 1 from transactions.booking_events where booking_id = ?
                    and assignment_version = ? and actor_type = 'EXECUTOR' and actor_user_id = ? and reason = ?)
                """, Boolean.class, bookingId, version, actor, reason));
    }

    public void assignmentEvent(UUID bookingId, long version, String status, String actorType,
            UUID actor, String reason, UUID fromMaster, UUID toMaster) {
        db.update("""
                insert into transactions.booking_events
                    (booking_id, status, actor_type, actor_user_id, reason, assignment_version, from_master_id, to_master_id)
                values (?, ?, ?, ?, ?, ?, ?, ?)
                """, bookingId, status, actorType, actor, reason, version, fromMaster, toMaster);
    }

    private BookingView view(UUID user, UUID id) {
        return query(user, id, false, 1, 0).stream().findFirst()
                .orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "BOOKING_NOT_FOUND", "Booking not found"));
    }

    private static OffsetDateTime localTime(OffsetDateTime value, String category) {
        return "HEALTH".equals(category) ? value.atZoneSameInstant(java.time.ZoneId.of("Asia/Almaty")).toOffsetDateTime() : value;
    }

    private List<BookingView> query(UUID user, UUID id, boolean healthOnly, int limit, int offset) {
        return db.query("""
                select id, venue_id, venue_name, venue_address, service_name, duration_minutes, master_id, master_name,
                       starts_at, ends_at, price_minor, currency, status, confirmation, comment,
                       (status in ('PENDING', 'CONFIRMED') and starts_at > now()) as cancellable, created_at, cancelled_at, category, address_text, area_sqm,
                       cancelled_by, cancel_reason, service_id, booking_number, discount_percent, original_price_minor,
                       (category = 'HEALTH' and status in ('PENDING', 'CONFIRMED') and
                           starts_at > now() + interval '2 hours' and reschedule_count < 2) as reschedulable,
                       (select method from transactions.auto_payments where booking_id = bookings.id and bookings.category = 'HEALTH') as payment_method,
                       (select status from transactions.auto_payments where booking_id = bookings.id and bookings.category = 'HEALTH') as payment_status
                from transactions.bookings where user_id = ? and (?::uuid is null or id = ?::uuid)
                and (not ? or category = 'HEALTH')
                order by starts_at desc, id limit ? offset ?
                """, (rs, row) -> new BookingView(rs.getString("id"), rs.getString("venue_id"), rs.getString("venue_name"),
                rs.getString("venue_address"), rs.getString("service_name"), rs.getInt("duration_minutes"),
                rs.getString("master_id"), rs.getString("master_name"), localTime(rs.getObject("starts_at", OffsetDateTime.class), rs.getString("category")),
                localTime(rs.getObject("ends_at", OffsetDateTime.class), rs.getString("category")), rs.getLong("price_minor"), rs.getString("currency"),
                rs.getString("status"), rs.getString("confirmation"), rs.getString("comment"), rs.getBoolean("cancellable"),
                rs.getObject("created_at", OffsetDateTime.class), rs.getObject("cancelled_at", OffsetDateTime.class),
                rs.getString("category"), rs.getString("address_text"), rs.getObject("area_sqm", Integer.class),
                rs.getString("cancelled_by"), rs.getString("cancel_reason"), rs.getString("payment_method"), rs.getString("payment_status"), rs.getString("service_id"),
                rs.getBoolean("reschedulable") && slots.healthEnabled(), rs.getString("booking_number"),
                rs.getObject("discount_percent", Integer.class), rs.getObject("original_price_minor", Long.class)),
                user, id, id, healthOnly, limit, offset);
    }
}
