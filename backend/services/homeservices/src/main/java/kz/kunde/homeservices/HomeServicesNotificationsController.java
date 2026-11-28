package kz.kunde.homeservices;

import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import java.util.UUID;
import kz.kunde.homeservices.HomeServiceNotifications.Page;
import kz.kunde.platform.FeatureToggles;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** Notification centre for customers and masters (consumer sign-in) and for partner staff. */
@RestController
@Validated
@ConditionalOnProperty(name = {"app.home-services.enabled", "app.booking.enabled", "app.identity.consumer-enabled", "app.auth.phone.enabled"},
        havingValue = "true")
class HomeServicesNotificationsController {
    private static final String USER = "/api/v1/home-services/notifications";
    private static final String PARTNER = "/api/v1/partner/partners/{partnerId}/home-services/notifications";
    private static final String CONSUMER_ACCESS = "@consumerAccessPolicy.allowed(authentication)";
    private static final String PARTNER_ACCESS = "@partnerAccessPolicy.allowed(authentication)";

    private final HomeServiceNotifications notifications;
    private final FeatureToggles toggles;

    HomeServicesNotificationsController(HomeServiceNotifications notifications, FeatureToggles toggles) {
        this.notifications = notifications;
        this.toggles = toggles;
    }

    @GetMapping(USER)
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Page> list(@AuthenticationPrincipal Jwt principal, @RequestParam(defaultValue = "30") @Min(1) @Max(100) int limit,
            @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int offset) {
        return ok(notifications.ofUser(user(principal), limit, offset));
    }

    @PostMapping(USER + "/{id}/read")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Void> read(@AuthenticationPrincipal Jwt principal, @PathVariable UUID id) {
        notifications.readUser(user(principal), id);
        return noContent();
    }

    @PostMapping(USER + "/read-all")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Void> readAll(@AuthenticationPrincipal Jwt principal) {
        notifications.readAllUser(user(principal));
        return noContent();
    }

    @GetMapping(PARTNER)
    @PreAuthorize(PARTNER_ACCESS)
    ResponseEntity<Page> partnerList(@AuthenticationPrincipal Jwt principal, @PathVariable UUID partnerId,
            @RequestParam(defaultValue = "30") @Min(1) @Max(100) int limit, @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int offset) {
        return ok(notifications.ofPartner(user(principal), partnerId, limit, offset));
    }

    @PostMapping(PARTNER + "/{id}/read")
    @PreAuthorize(PARTNER_ACCESS)
    ResponseEntity<Void> partnerRead(@AuthenticationPrincipal Jwt principal, @PathVariable UUID partnerId, @PathVariable UUID id) {
        notifications.readPartner(user(principal), partnerId, id);
        return noContent();
    }

    @PostMapping(PARTNER + "/read-all")
    @PreAuthorize(PARTNER_ACCESS)
    ResponseEntity<Void> partnerReadAll(@AuthenticationPrincipal Jwt principal, @PathVariable UUID partnerId) {
        notifications.readAllPartner(user(principal), partnerId);
        return noContent();
    }

    private UUID user(Jwt principal) {
        return HomeServicePhotoControllerSupport.actor(principal, toggles);
    }

    private static <T> ResponseEntity<T> ok(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }

    private static ResponseEntity<Void> noContent() {
        return ResponseEntity.noContent().cacheControl(CacheControl.noStore()).build();
    }
}
