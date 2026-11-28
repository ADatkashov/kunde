package kz.kunde.homeservices;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import kz.kunde.platform.ApiException;
import kz.kunde.platform.partner.PartnerDirectory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Internal notification centre (H5). Producers write a row in the same transaction as the business change, so a notification exists
 * exactly when its event committed. Rows carry a kind and ids only; the app words them. Recipients: the order's customer, its
 * current master, and the owning partner organization.
 */
@Service
// Booking-only like the visit controller that writes to it; the partner directory is looked up lazily for partner staff reads.
@ConditionalOnProperty(name = "app.booking.enabled", havingValue = "true")
class HomeServiceNotifications {
    record Item(UUID id, String kind, UUID bookingId, UUID subjectId, OffsetDateTime createdAt, boolean read) {}
    record Page(List<Item> items, long unread) {}

    private static final String COLUMNS = "id, kind, booking_id, subject_id, created_at, read_at is not null";

    private final JdbcTemplate db;
    private final ObjectProvider<PartnerDirectory> partners;

    HomeServiceNotifications(JdbcTemplate db, ObjectProvider<PartnerDirectory> partners) {
        this.db = db;
        this.partners = partners;
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void toCustomer(UUID booking, String kind, UUID subject) {
        db.update("""
                insert into marketplace.home_service_notifications (venue_id, recipient_user_id, kind, booking_id, subject_id)
                select b.venue_id, b.user_id, ?, b.id, ? from transactions.bookings b where b.id = ? and b.category = 'CLEANING'
                """, kind, subject, booking);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void toExecutor(UUID booking, String kind, UUID subject) {
        db.update("""
                insert into marketplace.home_service_notifications (venue_id, recipient_user_id, kind, booking_id, subject_id)
                select b.venue_id, m.user_id, ?, b.id, ? from transactions.bookings b
                join marketplace.booking_masters m on m.id = b.master_id and m.venue_id = b.venue_id
                where b.id = ? and b.category = 'CLEANING' and m.user_id is not null
                """, kind, subject, booking);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    void toPartner(UUID booking, String kind, UUID subject) {
        db.update("""
                insert into marketplace.home_service_notifications (venue_id, recipient_partner_id, kind, booking_id, subject_id)
                select b.venue_id, v.partner_id, ?, b.id, ? from transactions.bookings b
                join marketplace.booking_venues v on v.id = b.venue_id
                where b.id = ? and b.category = 'CLEANING' and v.partner_id is not null
                """, kind, subject, booking);
    }

    @Transactional(readOnly = true)
    Page ofUser(UUID user, int limit, int offset) {
        return new Page(db.query("select " + COLUMNS + " from marketplace.home_service_notifications where recipient_user_id = ? "
                + "order by created_at desc, id limit ? offset ?", (rs, n) -> item(rs), user, limit, offset),
                db.queryForObject("select count(*) from marketplace.home_service_notifications where recipient_user_id = ? and read_at is null",
                        Long.class, user));
    }

    @Transactional
    void readUser(UUID user, UUID id) {
        int updated = db.update("update marketplace.home_service_notifications set read_at = coalesce(read_at, now()) where id = ? and recipient_user_id = ?", id, user);
        if (updated != 1) {
            throw notFound();
        }
    }

    @Transactional
    void readAllUser(UUID user) {
        db.update("update marketplace.home_service_notifications set read_at = now() where recipient_user_id = ? and read_at is null", user);
    }

    @Transactional
    Page ofPartner(UUID user, UUID partner, int limit, int offset) {
        requireStaff(user, partner);
        return new Page(db.query("select " + COLUMNS + " from marketplace.home_service_notifications where recipient_partner_id = ? "
                + "order by created_at desc, id limit ? offset ?", (rs, n) -> item(rs), partner, limit, offset),
                db.queryForObject("select count(*) from marketplace.home_service_notifications where recipient_partner_id = ? and read_at is null",
                        Long.class, partner));
    }

    @Transactional
    void readPartner(UUID user, UUID partner, UUID id) {
        requireStaff(user, partner);
        int updated = db.update("update marketplace.home_service_notifications set read_at = coalesce(read_at, now()) where id = ? and recipient_partner_id = ?", id, partner);
        if (updated != 1) {
            throw notFound();
        }
    }

    @Transactional
    void readAllPartner(UUID user, UUID partner) {
        requireStaff(user, partner);
        db.update("update marketplace.home_service_notifications set read_at = now() where recipient_partner_id = ? and read_at is null", partner);
    }

    private void requireStaff(UUID user, UUID partner) {
        PartnerDirectory directory = partners.getIfAvailable();
        if (directory == null || !directory.lockActiveStaffOfApprovedPartner(user, partner)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "PARTNER_NOT_FOUND", "Partner not found");
        }
    }

    private static Item item(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new Item(rs.getObject(1, UUID.class), rs.getString(2), rs.getObject(3, UUID.class), rs.getObject(4, UUID.class),
                rs.getObject(5, OffsetDateTime.class), rs.getBoolean(6));
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "NOTIFICATION_NOT_FOUND", "Notification not found");
    }
}
