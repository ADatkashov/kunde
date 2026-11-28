package kz.kunde.homeservices;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import kz.kunde.homeservices.HomeServiceBookingPhotos.Actor;
import kz.kunde.homeservices.HomeServiceBookingPhotos.Role;
import kz.kunde.homeservices.HomeServiceEstimates.Created;
import kz.kunde.homeservices.HomeServiceEstimates.ItemInput;
import kz.kunde.homeservices.HomeServiceEstimates.Kind;
import kz.kunde.homeservices.HomeServiceEstimates.Overview;
import kz.kunde.platform.FeatureToggles;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** Estimates and extra work: the master proposes, the customer decides, Partner and Admin read the history. */
@RestController
@Validated
@ConditionalOnProperty(name = {"app.home-services.enabled", "app.booking.enabled", "app.identity.consumer-enabled", "app.auth.phone.enabled"},
        havingValue = "true")
class HomeServicesEstimatesController {
    private static final String CUSTOMER = "/api/v1/home-services/bookings/{bookingId}/estimates";
    private static final String EXECUTOR = "/api/v1/executor/home-services/jobs/{bookingId}/estimates";
    private static final String PARTNER = "/api/v1/partner/partners/{partnerId}/home-services/orders/{bookingId}/estimates";
    private static final String ADMIN = "/api/v1/admin/home-services/orders/{bookingId}/estimates";
    private static final String CONSUMER_ACCESS = "@consumerAccessPolicy.allowed(authentication)";
    private static final String ADMIN_ACCESS = "@adminAccessPolicy.allowed(authentication)";
    private static final String PARTNER_ACCESS = "@partnerAccessPolicy.allowed(authentication)";

    record ItemRequest(@NotBlank @Size(max = 200) String title, @Min(1) @Max(1000) int quantity,
            @Min(1) @Max(10_000_000_000L) long unitPriceMinor) {}
    record ProposeRequest(@NotNull Kind kind, @NotNull @Size(min = 3, max = 1000) String reason,
            @NotEmpty @Size(max = HomeServiceEstimates.MAX_ITEMS) List<@Valid ItemRequest> items) {}
    record DecisionRequest(@NotNull @Pattern(regexp = "ACCEPT|REJECT") String action, @Size(max = 500) String note,
            @NotNull @Min(0) Long expectedVersion) {}

    private final HomeServiceEstimates estimates;
    private final FeatureToggles toggles;

    HomeServicesEstimatesController(HomeServiceEstimates estimates, FeatureToggles toggles) {
        this.estimates = estimates;
        this.toggles = toggles;
    }

    @PostMapping(EXECUTOR)
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Overview> propose(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId,
            @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody ProposeRequest body) {
        Created created = estimates.propose(actor(principal, Role.EXECUTOR, null), bookingId, key, body.kind(), body.reason(),
                body.items().stream().map(i -> new ItemInput(i.title(), i.quantity(), i.unitPriceMinor())).toList());
        return ResponseEntity.status(created.created() ? HttpStatus.CREATED : HttpStatus.OK).cacheControl(CacheControl.noStore()).body(created.overview());
    }

    @GetMapping(EXECUTOR)
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Overview> executorOverview(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId) {
        return ok(estimates.overview(actor(principal, Role.EXECUTOR, null), bookingId));
    }

    @PostMapping(EXECUTOR + "/{estimateId}/withdraw")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Overview> withdraw(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId, @PathVariable UUID estimateId) {
        return ok(estimates.withdraw(actor(principal, Role.EXECUTOR, null), bookingId, estimateId));
    }

    @GetMapping(CUSTOMER)
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Overview> customerOverview(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId) {
        return ok(estimates.overview(actor(principal, Role.CUSTOMER, null), bookingId));
    }

    @PostMapping(CUSTOMER + "/{estimateId}/decision")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Overview> decide(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId, @PathVariable UUID estimateId,
            @Valid @RequestBody DecisionRequest body) {
        return ok(estimates.decide(actor(principal, Role.CUSTOMER, null), bookingId, estimateId, "ACCEPT".equals(body.action()), body.note(), body.expectedVersion()));
    }

    @GetMapping(PARTNER)
    @PreAuthorize(PARTNER_ACCESS)
    ResponseEntity<Overview> partnerOverview(@AuthenticationPrincipal Jwt principal, @PathVariable UUID partnerId, @PathVariable UUID bookingId) {
        return ok(estimates.overview(actor(principal, Role.PARTNER, partnerId), bookingId));
    }

    @GetMapping(ADMIN)
    @PreAuthorize(ADMIN_ACCESS)
    ResponseEntity<Overview> adminOverview(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId) {
        return ok(estimates.overview(actor(principal, Role.ADMIN, null), bookingId));
    }

    private Actor actor(Jwt principal, Role role, UUID partner) {
        return new Actor(HomeServicePhotoControllerSupport.actor(principal, toggles), role, partner);
    }

    private static <T> ResponseEntity<T> ok(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
