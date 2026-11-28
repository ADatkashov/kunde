package kz.kunde.homeservices;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import kz.kunde.homeservices.HomeServiceCatalogPhotos.Viewer;
import kz.kunde.homeservices.HomeServicePhotos.Access;
import kz.kunde.homeservices.HomeServicePhotos.Moderation;
import kz.kunde.homeservices.HomeServicePhotos.Photo;
import kz.kunde.homeservices.HomeServicePhotos.Purpose;
import kz.kunde.homeservices.HomeServicePhotos.ReadUrl;
import kz.kunde.platform.FeatureToggles;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = {"app.home-services.enabled", "app.home-services.photos.enabled", "app.booking.enabled",
        "app.identity.consumer-enabled", "app.auth.phone.enabled"}, havingValue = "true")
class HomeServicesCatalogPhotosController {
    private static final String CATALOG = "/api/v1/home-services/{subject:offers|reviews}/{id}/photos";
    private static final String AUTHOR = "/api/v1/home-services/my-reviews/{id}/photos";
    private static final String PARTNER = "/api/v1/partner/partners/{partnerId}/home-services/offers/{id}/photos";
    private static final String ADMIN = "/api/v1/admin/home-services/{subject:offers|reviews}/{id}/photos";
    private static final String CONSUMER_ACCESS = "@consumerAccessPolicy.allowed(authentication)";
    private static final String PARTNER_ACCESS = "@partnerAccessPolicy.allowed(authentication)";
    private static final String ADMIN_ACCESS = "@adminAccessPolicy.allowed(authentication)";

    private final HomeServicePhotos photos;
    private final HomeServiceCatalogPhotos catalog;
    private final FeatureToggles toggles;

    HomeServicesCatalogPhotosController(HomeServicePhotos photos, HomeServiceCatalogPhotos catalog, FeatureToggles toggles) {
        this.photos = photos;
        this.catalog = catalog;
        this.toggles = toggles;
    }

    @GetMapping(CATALOG)
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<List<Photo>> published(@AuthenticationPrincipal Jwt principal, @PathVariable String subject, @PathVariable UUID id) {
        return ok(photos.list(access(principal, subject, id, Viewer.PUBLIC, null)));
    }

    @GetMapping(CATALOG + "/{photoId}")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<ReadUrl> publishedPhoto(@AuthenticationPrincipal Jwt principal, @PathVariable String subject,
            @PathVariable UUID id, @PathVariable UUID photoId) {
        return ok(photos.read(access(principal, subject, id, Viewer.PUBLIC, null), photoId));
    }

    @GetMapping(AUTHOR)
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<List<Photo>> authorList(@AuthenticationPrincipal Jwt principal, @PathVariable UUID id) {
        return ok(photos.list(access(principal, "reviews", id, Viewer.AUTHOR, null)));
    }

    @GetMapping(AUTHOR + "/{photoId}")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<ReadUrl> authorRead(@AuthenticationPrincipal Jwt principal, @PathVariable UUID id, @PathVariable UUID photoId) {
        return ok(photos.read(access(principal, "reviews", id, Viewer.AUTHOR, null), photoId));
    }

    @PostMapping(path = AUTHOR, consumes = {"image/jpeg", "image/png"})
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Photo> uploadReviewPhoto(@AuthenticationPrincipal Jwt principal, @PathVariable UUID id,
            @RequestHeader("Idempotency-Key") UUID key, HttpServletRequest request) throws IOException {
        return ok(HomeServicePhotoControllerSupport.upload(photos, access(principal, "reviews", id, Viewer.AUTHOR, null), Purpose.REVIEW, key, request));
    }

    @DeleteMapping(AUTHOR + "/{photoId}")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Void> deleteReviewPhoto(@AuthenticationPrincipal Jwt principal, @PathVariable UUID id, @PathVariable UUID photoId) {
        photos.delete(access(principal, "reviews", id, Viewer.AUTHOR, null), photoId);
        return noContent();
    }

    @GetMapping(PARTNER)
    @PreAuthorize(PARTNER_ACCESS)
    ResponseEntity<List<Photo>> gallery(@AuthenticationPrincipal Jwt principal, @PathVariable UUID partnerId, @PathVariable UUID id) {
        return ok(photos.list(access(principal, "offers", id, Viewer.PARTNER_READ, partnerId)));
    }

    @GetMapping(PARTNER + "/{photoId}")
    @PreAuthorize(PARTNER_ACCESS)
    ResponseEntity<ReadUrl> galleryPhoto(@AuthenticationPrincipal Jwt principal, @PathVariable UUID partnerId,
            @PathVariable UUID id, @PathVariable UUID photoId) {
        return ok(photos.read(access(principal, "offers", id, Viewer.PARTNER_READ, partnerId), photoId));
    }

    @PostMapping(path = PARTNER, consumes = {"image/jpeg", "image/png"})
    @PreAuthorize(PARTNER_ACCESS)
    ResponseEntity<Photo> uploadGalleryPhoto(@AuthenticationPrincipal Jwt principal, @PathVariable UUID partnerId, @PathVariable UUID id,
            @RequestHeader("Idempotency-Key") UUID key, HttpServletRequest request) throws IOException {
        return ok(HomeServicePhotoControllerSupport.upload(photos, access(principal, "offers", id, Viewer.PARTNER_WRITE, partnerId), Purpose.GALLERY, key, request));
    }

    @DeleteMapping(PARTNER + "/{photoId}")
    @PreAuthorize(PARTNER_ACCESS)
    ResponseEntity<Void> deleteGalleryPhoto(@AuthenticationPrincipal Jwt principal, @PathVariable UUID partnerId,
            @PathVariable UUID id, @PathVariable UUID photoId) {
        photos.delete(access(principal, "offers", id, Viewer.PARTNER_WRITE, partnerId), photoId);
        return noContent();
    }

    @GetMapping(ADMIN)
    @PreAuthorize(ADMIN_ACCESS)
    ResponseEntity<List<Photo>> adminGallery(@AuthenticationPrincipal Jwt principal, @PathVariable String subject, @PathVariable UUID id) {
        return ok(photos.list(access(principal, subject, id, Viewer.ADMIN, null)));
    }

    @GetMapping(ADMIN + "/{photoId}")
    @PreAuthorize(ADMIN_ACCESS)
    ResponseEntity<ReadUrl> adminGalleryPhoto(@AuthenticationPrincipal Jwt principal, @PathVariable String subject,
            @PathVariable UUID id, @PathVariable UUID photoId) {
        return ok(photos.read(access(principal, subject, id, Viewer.ADMIN, null), photoId));
    }

    @PutMapping(ADMIN + "/{photoId}/moderation")
    @PreAuthorize(ADMIN_ACCESS)
    ResponseEntity<Void> moderate(@AuthenticationPrincipal Jwt principal, @PathVariable String subject, @PathVariable UUID id,
            @PathVariable UUID photoId, @RequestParam Moderation decision) {
        photos.moderate(access(principal, subject, id, Viewer.ADMIN, null), photoId, decision);
        return noContent();
    }

    private Supplier<Access> access(Jwt principal, String subject, UUID id, Viewer viewer, UUID partner) {
        UUID actor = HomeServicePhotoControllerSupport.actor(principal, toggles);
        return "offers".equals(subject) ? () -> catalog.offer(actor, id, viewer, partner) : () -> catalog.review(actor, id, viewer);
    }

    private static <T> ResponseEntity<T> ok(T result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }

    private static ResponseEntity<Void> noContent() {
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
}
