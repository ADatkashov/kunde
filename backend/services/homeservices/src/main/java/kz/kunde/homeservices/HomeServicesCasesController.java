package kz.kunde.homeservices;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import kz.kunde.homeservices.HomeServiceCases.Actor;
import kz.kunde.homeservices.HomeServiceCases.CaseOrder;
import kz.kunde.platform.FeatureToggles;
import kz.kunde.platform.support.SupportCaseDirectory.HomeCaseQuery;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCase;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCaseDecision;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCaseDetail;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCaseKind;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCaseMessage;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCaseReason;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCaseRole;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCaseSummary;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.format.annotation.DateTimeFormat;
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
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@Validated
@ConditionalOnProperty(name = {"app.booking.enabled", "app.identity.consumer-enabled", "app.auth.phone.enabled"}, havingValue = "true")
class HomeServicesCasesController {
    private static final String CUSTOMER = "/api/v1/home-services/bookings/{order}/cases";
    private static final String EXECUTOR = "/api/v1/executor/home-services/jobs/{order}/cases";
    private static final String PARTNER = "/api/v1/partner/partners/{partner}/home-services/orders/{order}/cases";
    private static final String ADMIN = "/api/v1/admin/home-services/orders/{order}/cases";
    private static final String CONSUMER_ACCESS = "@consumerAccessPolicy.allowed(authentication)";
    private static final String PARTNER_ACCESS = "@partnerAccessPolicy.allowed(authentication)";
    private static final String ADMIN_ACCESS = "@adminAccessPolicy.allowed(authentication)";

    record Open(@NotNull OrderCaseKind kind, @NotNull OrderCaseReason reason,
                @NotBlank @Size(max = 2000) String description) {}
    record Reply(@NotBlank @Size(max = 2000) String message) {}
    record Decide(@NotNull OrderCaseDecision decision, @NotBlank @Size(min = 3, max = 2000) String note, @NotNull @Min(0) Long expectedVersion) {}

    private final HomeServiceCases cases;
    private final FeatureToggles toggles;

    HomeServicesCasesController(HomeServiceCases cases, FeatureToggles toggles) {
        this.cases = cases;
        this.toggles = toggles;
    }

    @GetMapping("/api/v1/home-services/cases/availability")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<Map<String, Boolean>> availability(@AuthenticationPrincipal Jwt principal) {
        actor(principal);
        return ok(Map.of("enabled", true));
    }

    @PostMapping(CUSTOMER)
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<OrderCase> open(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order,
            @RequestHeader("Idempotency-Key") String key, @Valid @RequestBody Open request) {
        var opened = cases.open(actor(principal), order, key, request.kind(), request.reason(), request.description());
        return ResponseEntity.status(opened.created() ? HttpStatus.CREATED : HttpStatus.OK)
                .cacheControl(CacheControl.noStore()).body(opened.item());
    }

    @GetMapping(CUSTOMER)
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<List<OrderCaseSummary>> customerList(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order) {
        return ok(cases.list(new Actor(actor(principal), OrderCaseRole.CUSTOMER, null), order));
    }

    @GetMapping(CUSTOMER + "/{id}")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<OrderCaseDetail> customerDetail(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order, @PathVariable UUID id) {
        return ok(cases.detail(new Actor(actor(principal), OrderCaseRole.CUSTOMER, null), order, id));
    }

    @PostMapping(CUSTOMER + "/{id}/replies")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<OrderCaseMessage> customerReply(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order, @PathVariable UUID id,
            @RequestHeader("Idempotency-Key") String key, @Valid @RequestBody Reply request) {
        return ok(cases.reply(new Actor(actor(principal), OrderCaseRole.CUSTOMER, null), order, id, key, request.message()));
    }

    @GetMapping("/api/v1/executor/home-services/case-orders")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<List<CaseOrder>> caseOrders(@AuthenticationPrincipal Jwt principal) {
        return ok(cases.completedOrdersWithCases(actor(principal)));
    }

    @GetMapping(EXECUTOR)
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<List<OrderCaseSummary>> executorList(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order) {
        return ok(cases.list(new Actor(actor(principal), OrderCaseRole.EXECUTOR, null), order));
    }

    @GetMapping(EXECUTOR + "/{id}")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<OrderCaseDetail> executorDetail(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order, @PathVariable UUID id) {
        return ok(cases.detail(new Actor(actor(principal), OrderCaseRole.EXECUTOR, null), order, id));
    }

    @PostMapping(EXECUTOR + "/{id}/replies")
    @PreAuthorize(CONSUMER_ACCESS)
    ResponseEntity<OrderCaseMessage> executorReply(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order, @PathVariable UUID id,
            @RequestHeader("Idempotency-Key") String key, @Valid @RequestBody Reply request) {
        return ok(cases.reply(new Actor(actor(principal), OrderCaseRole.EXECUTOR, null), order, id, key, request.message()));
    }

    @GetMapping(PARTNER)
    @PreAuthorize(PARTNER_ACCESS)
    ResponseEntity<List<OrderCaseSummary>> partnerList(@AuthenticationPrincipal Jwt principal, @PathVariable UUID partner, @PathVariable UUID order) {
        return ok(cases.list(new Actor(actor(principal), OrderCaseRole.PARTNER, partner), order));
    }

    @GetMapping(PARTNER + "/{id}")
    @PreAuthorize(PARTNER_ACCESS)
    ResponseEntity<OrderCaseDetail> partnerDetail(@AuthenticationPrincipal Jwt principal, @PathVariable UUID partner, @PathVariable UUID order,
            @PathVariable UUID id) {
        return ok(cases.detail(new Actor(actor(principal), OrderCaseRole.PARTNER, partner), order, id));
    }

    @PostMapping(PARTNER + "/{id}/replies")
    @PreAuthorize(PARTNER_ACCESS)
    ResponseEntity<OrderCaseMessage> partnerReply(@AuthenticationPrincipal Jwt principal, @PathVariable UUID partner, @PathVariable UUID order,
            @PathVariable UUID id, @RequestHeader("Idempotency-Key") String key, @Valid @RequestBody Reply request) {
        return ok(cases.reply(new Actor(actor(principal), OrderCaseRole.PARTNER, partner), order, id, key, request.message()));
    }

    @GetMapping("/api/v1/admin/home-services/cases")
    @PreAuthorize(ADMIN_ACCESS)
    ResponseEntity<List<OrderCase>> adminQueue(@AuthenticationPrincipal Jwt principal,
            @RequestParam(required = false) @Pattern(regexp = "OPEN|RESOLVED") String status,
            @RequestParam(required = false) @Pattern(regexp = "COMPLAINT|WARRANTY") String kind,
            @RequestParam(required = false) @Pattern(regexp = "SERVICE_NOT_DELIVERED|QUALITY|DAMAGE|CONDUCT|NO_SHOW|INCOMPLETE_WORK|UNAGREED_EXTRA_COST|OTHER|DEFECT_RETURNED") String reason,
            @RequestParam(required = false) UUID city,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE_TIME) OffsetDateTime to,
            @RequestParam(required = false) @Size(max = 100) String q,
            @RequestParam(defaultValue = "30") @Min(1) @Max(100) int limit, @RequestParam(defaultValue = "0") @Min(0) @Max(10000) int offset) {
        return ok(cases.queue(actor(principal), new HomeCaseQuery(status, kind == null ? null : OrderCaseKind.valueOf(kind),
                reason == null ? null : OrderCaseReason.valueOf(reason), city, from, to, q), limit, offset));
    }

    @GetMapping(ADMIN)
    @PreAuthorize(ADMIN_ACCESS)
    ResponseEntity<List<OrderCaseSummary>> adminList(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order) {
        return ok(cases.list(new Actor(actor(principal), OrderCaseRole.ADMIN, null), order));
    }

    @GetMapping(ADMIN + "/{id}")
    @PreAuthorize(ADMIN_ACCESS)
    ResponseEntity<OrderCaseDetail> adminDetail(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order, @PathVariable UUID id) {
        return ok(cases.detail(new Actor(actor(principal), OrderCaseRole.ADMIN, null), order, id));
    }

    @PostMapping(ADMIN + "/{id}/replies")
    @PreAuthorize(ADMIN_ACCESS)
    ResponseEntity<OrderCaseMessage> adminReply(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order, @PathVariable UUID id,
            @RequestHeader("Idempotency-Key") String key, @Valid @RequestBody Reply request) {
        return ok(cases.reply(new Actor(actor(principal), OrderCaseRole.ADMIN, null), order, id, key, request.message()));
    }

    @PutMapping(ADMIN + "/{id}/decision")
    @PreAuthorize(ADMIN_ACCESS)
    ResponseEntity<OrderCase> decide(@AuthenticationPrincipal Jwt principal, @PathVariable UUID order, @PathVariable UUID id,
            @Valid @RequestBody Decide request) {
        return ok(cases.decide(actor(principal), order, id, request.decision(), request.note(), request.expectedVersion()));
    }

    private UUID actor(Jwt principal) {
        return HomeServicePhotoControllerSupport.actor(principal, toggles);
    }

    private static <T> ResponseEntity<T> ok(T body) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(body);
    }
}
