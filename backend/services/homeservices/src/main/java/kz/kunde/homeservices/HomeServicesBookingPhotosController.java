package kz.kunde.homeservices;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import kz.kunde.homeservices.HomeServiceBookingPhotos.Actor;
import kz.kunde.homeservices.HomeServiceBookingPhotos.Photo;
import kz.kunde.homeservices.HomeServiceBookingPhotos.Purpose;
import kz.kunde.homeservices.HomeServiceBookingPhotos.ReadUrl;
import kz.kunde.homeservices.HomeServiceBookingPhotos.Role;
import kz.kunde.platform.ApiException;
import kz.kunde.platform.FeatureToggles;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = {"app.home-services.enabled", "app.home-services.photos.enabled", "app.booking.enabled",
        "app.identity.consumer-enabled", "app.auth.phone.enabled"}, havingValue = "true")
class HomeServicesBookingPhotosController {
    private static final String CUSTOMER = "/api/v1/home-services/bookings/{bookingId}/photos";
    private static final String EXECUTOR = "/api/v1/executor/home-services/jobs/{bookingId}/photos";
    private static final String ADMIN = "/api/v1/admin/home-services/orders/{bookingId}/photos";
    private static final String PARTNER = "/api/v1/partner/partners/{partnerId}/home-services/orders/{bookingId}/photos";
    private static final String CONSUMER_ACCESS = "@consumerAccessPolicy.allowed(authentication)";
    private static final String ADMIN_ACCESS = "@adminAccessPolicy.allowed(authentication)";
    private static final String PARTNER_ACCESS = "@partnerAccessPolicy.allowed(authentication)";

    private final HomeServiceBookingPhotos photos;
    private final FeatureToggles toggles;

    HomeServicesBookingPhotosController(HomeServiceBookingPhotos photos, FeatureToggles toggles) {
        this.photos = photos;
        this.toggles = toggles;
    }

    @PostMapping(path = CUSTOMER, consumes = {"image/jpeg", "image/png"})
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Photo> uploadProblem(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId,
            @RequestHeader("Idempotency-Key") UUID idempotencyKey, HttpServletRequest request) throws IOException {
        return upload(new Actor(user(principal), Role.CUSTOMER, null), bookingId, Purpose.PROBLEM, idempotencyKey, request);
    }

    @PostMapping(path = EXECUTOR, consumes = {"image/jpeg", "image/png"})
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Photo> uploadReport(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId,
            @RequestParam Purpose purpose, @RequestHeader("Idempotency-Key") UUID idempotencyKey, HttpServletRequest request)
            throws IOException {
        if (purpose == Purpose.PROBLEM) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "PHOTO_PURPOSE_INVALID", "Select BEFORE, AFTER or EXTRA");
        }
        return upload(new Actor(user(principal), Role.EXECUTOR, null), bookingId, purpose, idempotencyKey, request);
    }

    @GetMapping(CUSTOMER)
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<List<Photo>> customerList(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId) {
        return ok(photos.list(new Actor(user(principal), Role.CUSTOMER, null), bookingId));
    }

    @GetMapping(CUSTOMER + "/{photoId}")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<ReadUrl> customerRead(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId,
            @PathVariable UUID photoId) {
        return ok(photos.read(new Actor(user(principal), Role.CUSTOMER, null), bookingId, photoId));
    }

    @DeleteMapping(CUSTOMER + "/{photoId}")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Void> customerDelete(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId, @PathVariable UUID photoId) {
        return delete(new Actor(user(principal), Role.CUSTOMER, null), bookingId, photoId);
    }

    @GetMapping(EXECUTOR)
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<List<Photo>> executorList(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId) {
        return ok(photos.list(new Actor(user(principal), Role.EXECUTOR, null), bookingId));
    }

    @GetMapping(EXECUTOR + "/{photoId}")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<ReadUrl> executorRead(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId,
            @PathVariable UUID photoId) {
        return ok(photos.read(new Actor(user(principal), Role.EXECUTOR, null), bookingId, photoId));
    }

    @DeleteMapping(EXECUTOR + "/{photoId}")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Void> executorDelete(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId, @PathVariable UUID photoId) {
        return delete(new Actor(user(principal), Role.EXECUTOR, null), bookingId, photoId);
    }

    @GetMapping(PARTNER)
    @PreAuthorize(PARTNER_ACCESS)
    ResponseEntity<List<Photo>> partnerList(@AuthenticationPrincipal Jwt principal, @PathVariable UUID partnerId,
            @PathVariable UUID bookingId) {
        return ok(photos.list(new Actor(user(principal), Role.PARTNER, partnerId), bookingId));
    }

    @GetMapping(PARTNER + "/{photoId}")
    @PreAuthorize(PARTNER_ACCESS)
    ResponseEntity<ReadUrl> partnerRead(@AuthenticationPrincipal Jwt principal, @PathVariable UUID partnerId,
            @PathVariable UUID bookingId, @PathVariable UUID photoId) {
        return ok(photos.read(new Actor(user(principal), Role.PARTNER, partnerId), bookingId, photoId));
    }

    @GetMapping(ADMIN)
    @PreAuthorize(ADMIN_ACCESS)
    ResponseEntity<List<Photo>> adminList(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId) {
        return ok(photos.list(new Actor(user(principal), Role.ADMIN, null), bookingId));
    }

    @GetMapping(ADMIN + "/{photoId}")
    @PreAuthorize(ADMIN_ACCESS)
    ResponseEntity<ReadUrl> adminRead(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId,
            @PathVariable UUID photoId) {
        return ok(photos.read(new Actor(user(principal), Role.ADMIN, null), bookingId, photoId));
    }

    private ResponseEntity<Photo> upload(Actor actor, UUID booking, Purpose purpose, UUID idempotencyKey,
            HttpServletRequest request) throws IOException {
        photos.requireAccess(actor, booking);
        if (request.getContentLengthLong() > HomeServicePhotoNormalizer.MAX_BYTES) {
            throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "PHOTO_TOO_LARGE", "The photo exceeds the size limit");
        }
        MediaType mediaType = MediaType.parseMediaType(request.getContentType());
        var input = HomeServicePhotoNormalizer.normalize(request.getInputStream(), mediaType.getType() + "/" + mediaType.getSubtype());
        return ok(photos.upload(actor, booking, purpose, idempotencyKey, input));
    }

    private ResponseEntity<Void> delete(Actor actor, UUID booking, UUID photoId) {
        photos.delete(actor, booking, photoId);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    private UUID user(Jwt principal) {
        if (!toggles.enabled(FeatureToggles.Feature.HOME_SERVICES)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "HOME_SERVICES_DISABLED", "Home Services is unavailable");
        }
        try {
            return UUID.fromString(principal.getSubject());
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Access is not allowed");
        }
    }

    private static <T> ResponseEntity<T> ok(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
