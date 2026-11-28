package kz.kunde.homeservices;

import java.net.URI;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;
import kz.kunde.platform.ApiException;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

@Service
@ConditionalOnProperty(name = {"app.home-services.enabled", "app.home-services.photos.enabled", "app.booking.enabled"}, havingValue = "true")
class HomeServicePhotos {
    private static final int MAX_PHOTOS_PER_PURPOSE = 6;
    private static final int CLEANUP_BATCH_SIZE = 20;
    private static final String SCOPED = """
            subject_type = ? and subject_id = ? and venue_id = ?
            and partner_id is not distinct from ?::uuid
            """;

    enum Purpose { PROBLEM, BEFORE, AFTER, EXTRA, GALLERY, REVIEW, EVIDENCE }
    enum Subject { BOOKING, OFFER, REVIEW, CASE }
    enum Moderation { PRIVATE, PENDING, PUBLISHED, HIDDEN }

    record Access(Subject subject, UUID id, UUID venue, UUID partner, UUID actor,
            boolean publishedOnly, boolean staff, Predicate<Purpose> editable) {}

    record Photo(UUID id, String purpose, String contentType, int byteSize, int width, int height, OffsetDateTime createdAt, Moderation moderation) {}
    record ReadUrl(URI url, int expiresInSeconds) {}
    private record Reservation(UUID id, String state, byte[] hash, Purpose purpose) {}
    private record StoredObject(UUID id, String contentType) {}

    private final JdbcTemplate db;
    private final HomeServicePhotoStorage storage;
    private final TransactionTemplate transactions;

    HomeServicePhotos(JdbcTemplate db, HomeServicePhotoStorage storage, PlatformTransactionManager transactionManager) {
        this.db = db;
        this.storage = storage;
        this.transactions = new TransactionTemplate(transactionManager);
    }

    void requireAccess(Supplier<Access> authorize) {
        transactions.executeWithoutResult(transaction -> authorize.get());
    }

    Photo upload(Supplier<Access> authorize, Purpose purpose, UUID idempotencyKey, HomeServicePhotoNormalizer.Photo input) {
        byte[] hash = sha256(input.bytes());
        UUID id = transactions.execute(transaction -> {
            Access scope = authorize.get();
            var previous = db.query("select id, state, content_sha256, purpose from marketplace.home_service_photos where "
                            + SCOPED + " and uploaded_by = ? and idempotency_key = ?",
                    (rs, n) -> new Reservation(rs.getObject(1, UUID.class), rs.getString(2), rs.getBytes(3), Purpose.valueOf(rs.getString(4))),
                    scope.subject().name(), scope.id(), scope.venue(), scope.partner(), scope.actor(), idempotencyKey).stream().findFirst();
            if (previous.isPresent()) {
                Reservation reservation = previous.get();
                if (purpose != reservation.purpose() || !MessageDigest.isEqual(hash, reservation.hash()) || "DELETED".equals(reservation.state())) {
                    throw new ApiException(HttpStatus.CONFLICT, "PHOTO_IDEMPOTENCY_CONFLICT", "Use a new key for a different upload");
                }
                return reservation.id();
            }
            requireEditable(scope, purpose);
            int count = db.queryForObject("select count(*) from marketplace.home_service_photos where " + SCOPED
                            + " and purpose = ? and state in ('PENDING', 'READY')",
                    Integer.class, scope.subject().name(), scope.id(), scope.venue(), scope.partner(), purpose.name());
            if (count >= MAX_PHOTOS_PER_PURPOSE) {
                throw new ApiException(HttpStatus.CONFLICT, "PHOTO_LIMIT_REACHED", "Too many photos for this order");
            }
            UUID photoId = UUID.randomUUID();
            db.update("""
                    insert into marketplace.home_service_photos
                        (id, subject_type, subject_id, venue_id, partner_id, uploaded_by, purpose,
                         idempotency_key, content_sha256, content_type, byte_size, width, height, moderation)
                    values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                    """, photoId, scope.subject().name(), scope.id(), scope.venue(), scope.partner(), scope.actor(), purpose.name(), idempotencyKey,
                    hash, input.contentType(), input.bytes().length, input.width(), input.height(),
                    (scope.subject() == Subject.BOOKING || scope.subject() == Subject.CASE) ? "PRIVATE" : "PENDING");
            return photoId;
        });

        return transactions.execute(transaction -> {
            Access scope = authorize.get();
            String state = db.query("select state from marketplace.home_service_photos where " + SCOPED + " and id = ? for update",
                    (rs, n) -> rs.getString(1), scope.subject().name(), scope.id(), scope.venue(), scope.partner(), id)
                    .stream().findFirst().orElseThrow(HomeServicePhotos::notFound);
            if ("PENDING".equals(state)) {
                requireEditable(scope, purpose);
                storage.putReserved(HomeServicePhotoStorage.key(id, input.contentType()), input);
                db.update("update marketplace.home_service_photos set state = 'READY', updated_at = now() where id = ?", id);
                audit(id, scope.actor(), "UPLOAD");
            }
            return readyPhotos(scope, id).stream().findFirst().orElseThrow(HomeServicePhotos::notFound);
        });
    }

    List<Photo> list(Supplier<Access> authorize) {
        return transactions.execute(transaction -> readyPhotos(authorize.get(), null));
    }

    ReadUrl read(Supplier<Access> authorize, UUID id) {
        return transactions.execute(transaction -> {
            Access scope = authorize.get();
            var photo = readyPhotos(scope, id).stream().findFirst()
                    .orElseThrow(HomeServicePhotos::notFound);
            var url = storage.signedRead(HomeServicePhotoStorage.key(id, photo.contentType()));
            if (scope.staff()) {
                audit(id, scope.actor(), "READ");
            }
            return new ReadUrl(url, HomeServicePhotoStorage.READ_TTL_SECONDS);
        });
    }

    void delete(Supplier<Access> authorize, UUID id) {
        transactions.executeWithoutResult(transaction -> {
            Access scope = authorize.get();
            var purpose = db.query("select purpose from marketplace.home_service_photos where " + SCOPED
                            + " and id = ? and (subject_type = 'OFFER' or uploaded_by = ?) and state <> 'DELETED' for update",
                    (rs, n) -> Purpose.valueOf(rs.getString(1)), scope.subject().name(), scope.id(), scope.venue(), scope.partner(), id, scope.actor())
                    .stream().findFirst();
            if (purpose.isPresent()) {
                requireEditable(scope, purpose.get());
                db.update("update marketplace.home_service_photos set state = 'DELETED', updated_at = now() where id = ?", id);
                audit(id, scope.actor(), "DELETE");
            }
        });
    }

    void moderate(Supplier<Access> authorize, UUID photo, Moderation decision) {
        transactions.executeWithoutResult(transaction -> {
            Access scope = authorize.get();
            if (!scope.staff() || (scope.subject() != Subject.OFFER && scope.subject() != Subject.REVIEW)
                    || (decision != Moderation.PUBLISHED && decision != Moderation.HIDDEN)) {
                throw new ApiException(HttpStatus.BAD_REQUEST, "PHOTO_MODERATION_INVALID", "Select PUBLISHED or HIDDEN");
            }
            var existing = readyPhotos(scope, photo).stream().findFirst().orElseThrow(HomeServicePhotos::notFound);
            if (decision != existing.moderation()) {
                db.update("update marketplace.home_service_photos set moderation = ?, updated_at = now() where id = ?", decision.name(), photo);
                audit(photo, scope.actor(), decision == Moderation.PUBLISHED ? "PUBLISH" : "HIDE");
            }
        });
    }

    @Scheduled(fixedDelay = 60000)
    void removeUnusedObjects() {
        for (int index = 0; index < CLEANUP_BATCH_SIZE; index++) {
            if (!Boolean.TRUE.equals(transactions.execute(transaction -> removeNextUnusedObject()))) {
                break;
            }
        }
    }

    private boolean removeNextUnusedObject() {
        var rows = db.query("""
                select id, content_type from marketplace.home_service_photos
                where object_removed_at is null
                  and (state = 'DELETED' or (state = 'PENDING' and updated_at < now() - interval '1 day'))
                order by updated_at, id limit 1 for update skip locked
                """, (rs, n) -> new StoredObject(rs.getObject(1, UUID.class), rs.getString(2)));
        if (rows.isEmpty()) {
            return false;
        }
        StoredObject object = rows.getFirst();
        storage.delete(HomeServicePhotoStorage.key(object.id(), object.contentType()));
        db.update("""
                update marketplace.home_service_photos set state = 'DELETED', object_removed_at = now(), updated_at = now()
                where id = ?
                """, object.id());
        return true;
    }

    private List<Photo> readyPhotos(Access scope, UUID id) {
        return db.query("""
                select id, purpose, content_type, byte_size, width, height, created_at, moderation
                from marketplace.home_service_photos where
                """ + SCOPED + " and state = 'READY' and (? = false or moderation = 'PUBLISHED')"
                        + " and (?::uuid is null or id = ?) order by created_at, id",
                (rs, n) -> new Photo(rs.getObject(1, UUID.class), rs.getString(2), rs.getString(3), rs.getInt(4),
                        rs.getInt(5), rs.getInt(6), rs.getObject(7, OffsetDateTime.class), Moderation.valueOf(rs.getString(8))),
                scope.subject().name(), scope.id(), scope.venue(), scope.partner(), scope.publishedOnly(), id, id);
    }

    private void audit(UUID photo, UUID actor, String action) {
        db.update("insert into marketplace.home_service_photo_events (photo_id, actor_id, action) values (?, ?, ?)", photo, actor, action);
    }

    private static void requireEditable(Access scope, Purpose purpose) {
        if (!scope.editable().test(purpose)) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_PHOTOS_LOCKED", "This photo cannot change at the current stage");
        }
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "PHOTO_NOT_FOUND", "Photo not found");
    }

    private static byte[] sha256(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException unavailable) {
            throw new IllegalStateException("SHA-256 is required", unavailable);
        }
    }
}
