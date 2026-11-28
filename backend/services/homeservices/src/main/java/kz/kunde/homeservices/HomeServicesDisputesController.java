package kz.kunde.homeservices;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.UUID;
import kz.kunde.homeservices.HomeServiceBookingPhotos.Actor;
import kz.kunde.homeservices.HomeServiceBookingPhotos.Role;
import kz.kunde.homeservices.HomeServiceDisputes.Created;
import kz.kunde.homeservices.HomeServiceDisputes.Detail;
import kz.kunde.homeservices.HomeServiceDisputes.Dispute;
import kz.kunde.homeservices.HomeServiceDisputes.Kind;
import kz.kunde.homeservices.HomeServiceDisputes.Resolution;
import kz.kunde.platform.ApiException;
import kz.kunde.platform.FeatureToggles;
import kz.kunde.platform.authz.AdminGrants;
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
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** H7 disputes and warranty claims for the four roles. Order access follows the photo contour; Admin needs HOME_SERVICES_OPERATIONS. */
@RestController
@Validated
@ConditionalOnProperty(name = {"app.home-services.enabled", "app.booking.enabled", "app.identity.consumer-enabled", "app.auth.phone.enabled"},
        havingValue = "true")
class HomeServicesDisputesController {
    private static final String CUSTOMER = "/api/v1/home-services/bookings/{bookingId}/disputes";
    private static final String EXECUTOR = "/api/v1/executor/home-services/jobs/{bookingId}/disputes";
    private static final String PARTNER = "/api/v1/partner/partners/{partnerId}/home-services/orders/{bookingId}/disputes";
    private static final String ADMIN = "/api/v1/admin/home-services/orders/{bookingId}/disputes";
    private static final String CONSUMER_ACCESS = "@consumerAccessPolicy.allowed(authentication)";
    private static final String ADMIN_ACCESS = "@adminAccessPolicy.allowed(authentication)";
    private static final String PARTNER_ACCESS = "@partnerAccessPolicy.allowed(authentication)";

    record OpenRequest(@NotNull Kind kind, @NotNull @Size(min = 1, max = 2000) String description) {}
    record ReplyRequest(@NotNull @Size(min = 1, max = 2000) String body) {}
    record ResolveRequest(@NotNull Resolution resolution, @NotNull @Size(min = 3, max = 2000) String note, @NotNull @Min(0) Long expectedVersion) {}

    private final HomeServiceDisputes disputes;
    private final FeatureToggles toggles;
    private final AdminGrants admins;

    HomeServicesDisputesController(HomeServiceDisputes disputes, FeatureToggles toggles, AdminGrants admins) {
        this.disputes = disputes;
        this.toggles = toggles;
        this.admins = admins;
    }

    @PostMapping(CUSTOMER)
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Detail> open(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId,
            @RequestHeader("Idempotency-Key") UUID key, @Valid @RequestBody OpenRequest body) {
        Created created = disputes.open(customer(principal), bookingId, key, body.kind(), body.description());
        return ResponseEntity.status(created.created() ? HttpStatus.CREATED : HttpStatus.OK).cacheControl(CacheControl.noStore()).body(created.detail());
    }

    @GetMapping(CUSTOMER)
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<List<Dispute>> customerList(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId) {
        return ok(disputes.forOrder(customer(principal), bookingId));
    }

    @GetMapping(CUSTOMER + "/{disputeId}")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Detail> customerGet(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId, @PathVariable UUID disputeId) {
        return ok(disputes.get(customer(principal), bookingId, disputeId));
    }

    @PostMapping(CUSTOMER + "/{disputeId}/messages")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Detail> customerReply(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId, @PathVariable UUID disputeId,
            @Valid @RequestBody ReplyRequest body) {
        return ok(disputes.reply(customer(principal), bookingId, disputeId, body.body()));
    }

    @GetMapping(EXECUTOR)
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<List<Dispute>> executorList(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId) {
        return ok(disputes.forOrder(new Actor(user(principal), Role.EXECUTOR, null), bookingId));
    }

    @GetMapping(EXECUTOR + "/{disputeId}")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Detail> executorGet(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId, @PathVariable UUID disputeId) {
        return ok(disputes.get(new Actor(user(principal), Role.EXECUTOR, null), bookingId, disputeId));
    }

    @PostMapping(EXECUTOR + "/{disputeId}/messages")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Detail> executorReply(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId, @PathVariable UUID disputeId,
            @Valid @RequestBody ReplyRequest body) {
        return ok(disputes.reply(new Actor(user(principal), Role.EXECUTOR, null), bookingId, disputeId, body.body()));
    }

    @GetMapping(PARTNER)
    @PreAuthorize(PARTNER_ACCESS)
    ResponseEntity<List<Dispute>> partnerList(@AuthenticationPrincipal Jwt principal, @PathVariable UUID partnerId, @PathVariable UUID bookingId) {
        return ok(disputes.forOrder(new Actor(user(principal), Role.PARTNER, partnerId), bookingId));
    }

    @GetMapping(PARTNER + "/{disputeId}")
    @PreAuthorize(PARTNER_ACCESS)
    ResponseEntity<Detail> partnerGet(@AuthenticationPrincipal Jwt principal, @PathVariable UUID partnerId, @PathVariable UUID bookingId,
            @PathVariable UUID disputeId) {
        return ok(disputes.get(new Actor(user(principal), Role.PARTNER, partnerId), bookingId, disputeId));
    }

    @PostMapping(PARTNER + "/{disputeId}/messages")
    @PreAuthorize(PARTNER_ACCESS)
    ResponseEntity<Detail> partnerReply(@AuthenticationPrincipal Jwt principal, @PathVariable UUID partnerId, @PathVariable UUID bookingId,
            @PathVariable UUID disputeId, @Valid @RequestBody ReplyRequest body) {
        return ok(disputes.reply(new Actor(user(principal), Role.PARTNER, partnerId), bookingId, disputeId, body.body()));
    }

    @GetMapping("/api/v1/admin/home-services/disputes")
    @PreAuthorize(ADMIN_ACCESS)
    ResponseEntity<List<Dispute>> adminQueue(@AuthenticationPrincipal Jwt principal, @RequestParam(required = false) @Pattern(regexp = "OPEN|RESOLVED") String status,
            @RequestParam(required = false) @Pattern(regexp = "QUALITY|NO_SHOW|INCOMPLETE_WORK|UNAGREED_EXTRA_COST|WARRANTY|OTHER") String kind,
            @RequestParam(required = false) UUID city,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE_TIME) java.time.OffsetDateTime from,
            @RequestParam(required = false) @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE_TIME) java.time.OffsetDateTime to,
            @RequestParam(required = false) @Size(max = 100) String q,
            @RequestParam(defaultValue = "30") @Min(1) @Max(100) int limit, @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int offset) {
        UUID admin = user(principal);
        admins.require(admin, AdminGrants.Permission.HOME_SERVICES_OPERATIONS);
        return ok(disputes.queue(status, kind, city, from, to, q, limit, offset));
    }

    @GetMapping(ADMIN)
    @PreAuthorize(ADMIN_ACCESS)
    ResponseEntity<List<Dispute>> adminList(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId) {
        return ok(disputes.forOrder(admin(principal), bookingId));
    }

    @GetMapping(ADMIN + "/{disputeId}")
    @PreAuthorize(ADMIN_ACCESS)
    ResponseEntity<Detail> adminGet(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId, @PathVariable UUID disputeId) {
        return ok(disputes.get(admin(principal), bookingId, disputeId));
    }

    @PostMapping(ADMIN + "/{disputeId}/messages")
    @PreAuthorize(ADMIN_ACCESS)
    ResponseEntity<Detail> adminReply(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId, @PathVariable UUID disputeId,
            @Valid @RequestBody ReplyRequest body) {
        return ok(disputes.reply(admin(principal), bookingId, disputeId, body.body()));
    }

    @PostMapping(ADMIN + "/{disputeId}/resolution")
    @PreAuthorize(ADMIN_ACCESS)
    ResponseEntity<Detail> adminResolve(@AuthenticationPrincipal Jwt principal, @PathVariable UUID bookingId, @PathVariable UUID disputeId,
            @Valid @RequestBody ResolveRequest body) {
        return ok(disputes.resolve(admin(principal), bookingId, disputeId, body.resolution(), body.note(), body.expectedVersion()));
    }

    private Actor customer(Jwt principal) {
        return new Actor(user(principal), Role.CUSTOMER, null);
    }

    private Actor admin(Jwt principal) {
        return new Actor(user(principal), Role.ADMIN, null);
    }

    private UUID user(Jwt principal) {
        return HomeServicePhotoControllerSupport.actor(principal, toggles);
    }

    private static <T> ResponseEntity<T> ok(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
