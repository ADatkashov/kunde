package kz.kunde.homeservices;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.function.Supplier;
import kz.kunde.homeservices.HomeServiceCases.Actor;
import kz.kunde.homeservices.HomeServicePhotos.Access;
import kz.kunde.homeservices.HomeServicePhotos.Photo;
import kz.kunde.homeservices.HomeServicePhotos.Purpose;
import kz.kunde.homeservices.HomeServicePhotos.ReadUrl;
import kz.kunde.platform.FeatureToggles;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCaseRole;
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
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@ConditionalOnProperty(name = {"app.home-services.enabled", "app.home-services.photos.enabled", "app.booking.enabled",
        "app.identity.consumer-enabled", "app.auth.phone.enabled"}, havingValue = "true")
class HomeServicesCasePhotosController {
    private static final String CUSTOMER = "/api/v1/home-services/bookings/{order}/cases/{id}/photos";
    private static final String EXECUTOR = "/api/v1/executor/home-services/jobs/{order}/cases/{id}/photos";
    private static final String PARTNER = "/api/v1/partner/partners/{partner}/home-services/orders/{order}/cases/{id}/photos";
    private static final String ADMIN = "/api/v1/admin/home-services/orders/{order}/cases/{id}/photos";
    private static final String CONSUMER_ACCESS = "@consumerAccessPolicy.allowed(authentication)";
    private static final String PARTNER_ACCESS = "@partnerAccessPolicy.allowed(authentication)";
    private static final String ADMIN_ACCESS = "@adminAccessPolicy.allowed(authentication)";

    private final HomeServiceCases cases;
    private final HomeServicePhotos photos;
    private final FeatureToggles toggles;

    HomeServicesCasePhotosController(HomeServiceCases cases, HomeServicePhotos photos, FeatureToggles toggles) {
        this.cases = cases;
        this.photos = photos;
        this.toggles = toggles;
    }

    @PostMapping(path = CUSTOMER, consumes = {"image/jpeg", "image/png"})
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Photo> upload(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order, @PathVariable UUID id,
            @RequestHeader("Idempotency-Key") UUID key, HttpServletRequest request) throws IOException {
        return ok(HomeServicePhotoControllerSupport.upload(photos,
                access(principal, OrderCaseRole.CUSTOMER, null, order, id), Purpose.EVIDENCE, key, request));
    }

    @DeleteMapping(CUSTOMER + "/{photo}")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Void> delete(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order, @PathVariable UUID id,
            @PathVariable UUID photo) {
        photos.delete(access(principal, OrderCaseRole.CUSTOMER, null, order, id), photo);
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }

    @GetMapping(CUSTOMER)
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<List<Photo>> customerList(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order, @PathVariable UUID id) {
        return ok(photos.list(access(principal, OrderCaseRole.CUSTOMER, null, order, id)));
    }

    @GetMapping(CUSTOMER + "/{photo}")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<ReadUrl> customerRead(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order, @PathVariable UUID id,
            @PathVariable UUID photo) {
        return ok(photos.read(access(principal, OrderCaseRole.CUSTOMER, null, order, id), photo));
    }

    @GetMapping(EXECUTOR)
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<List<Photo>> executorList(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order, @PathVariable UUID id) {
        return ok(photos.list(access(principal, OrderCaseRole.EXECUTOR, null, order, id)));
    }

    @GetMapping(EXECUTOR + "/{photo}")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<ReadUrl> executorRead(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order, @PathVariable UUID id,
            @PathVariable UUID photo) {
        return ok(photos.read(access(principal, OrderCaseRole.EXECUTOR, null, order, id), photo));
    }

    @GetMapping(PARTNER)
    @PreAuthorize(PARTNER_ACCESS)
    ResponseEntity<List<Photo>> partnerList(@AuthenticationPrincipal Jwt principal, @PathVariable UUID partner, @PathVariable UUID order,
            @PathVariable UUID id) {
        return ok(photos.list(access(principal, OrderCaseRole.PARTNER, partner, order, id)));
    }

    @GetMapping(PARTNER + "/{photo}")
    @PreAuthorize(PARTNER_ACCESS)
    ResponseEntity<ReadUrl> partnerRead(@AuthenticationPrincipal Jwt principal, @PathVariable UUID partner, @PathVariable UUID order,
            @PathVariable UUID id, @PathVariable UUID photo) {
        return ok(photos.read(access(principal, OrderCaseRole.PARTNER, partner, order, id), photo));
    }

    @GetMapping(ADMIN)
    @PreAuthorize(ADMIN_ACCESS)
    ResponseEntity<List<Photo>> adminList(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order, @PathVariable UUID id) {
        return ok(photos.list(access(principal, OrderCaseRole.ADMIN, null, order, id)));
    }

    @GetMapping(ADMIN + "/{photo}")
    @PreAuthorize(ADMIN_ACCESS)
    ResponseEntity<ReadUrl> adminRead(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order, @PathVariable UUID id,
            @PathVariable UUID photo) {
        return ok(photos.read(access(principal, OrderCaseRole.ADMIN, null, order, id), photo));
    }

    private Supplier<Access> access(Jwt principal, OrderCaseRole role, UUID partner, UUID order, UUID id) {
        var actor = new Actor(HomeServicePhotoControllerSupport.actor(principal, toggles), role, partner);
        return () -> cases.evidence(actor, order, id);
    }

    private static <T> ResponseEntity<T> ok(T result) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(result);
    }
}
