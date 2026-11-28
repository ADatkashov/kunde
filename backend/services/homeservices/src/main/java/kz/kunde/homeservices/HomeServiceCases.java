package kz.kunde.homeservices;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import kz.kunde.booking.BookingService;
import kz.kunde.booking.BookingService.HomePhotoScope;
import kz.kunde.homeservices.HomeServicePhotos.Access;
import kz.kunde.homeservices.HomeServicePhotos.Purpose;
import kz.kunde.homeservices.HomeServicePhotos.Subject;
import kz.kunde.platform.ApiException;
import kz.kunde.platform.authz.AdminGrants;
import kz.kunde.platform.events.DomainEvent;
import kz.kunde.platform.events.OutboxWriter;
import kz.kunde.platform.partner.PartnerDirectory;
import kz.kunde.platform.placement.CityDirectory;
import kz.kunde.platform.support.SupportCaseDirectory;
import kz.kunde.platform.support.SupportCaseDirectory.HomeOrder;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCase;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCaseDecision;
import kz.kunde.platform.support.SupportCaseDirectory.HomeCaseQuery;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCaseDetail;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCaseKind;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCaseMessage;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCaseOpened;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCaseReason;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCaseRole;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCaseSummary;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * Home Services rules on top of the Support case system, the single case and dispute system (ADR-028): who may open a case for an order and
 * when, the reasons, guarantee conditions, participant access, notifications and the facts for H5. Support owns the case itself:
 * messages, history, evidence, decision and audit. A case never changes order status or money.
 */
@Service
@ConditionalOnProperty(name = "app.booking.enabled", havingValue = "true")
class HomeServiceCases {
    record Actor(UUID user, OrderCaseRole role, UUID partner) {}
    record CaseOrder(UUID id, String serviceName, OffsetDateTime startsAt) {}
    private record CaseScope(HomeOrder order, UUID venue, UUID city) {}

    private static final Set<String> TERMINAL = Set.of("CANCELLED", "REJECTED", "EXPIRED", "DECLINED");

    private final BookingService bookings;
    private final SupportCaseDirectory cases;
    private final PartnerDirectory partners;
    private final AdminGrants grants;
    private final CityDirectory cities;
    private final OutboxWriter outbox;
    private final HomeServiceNotifications notifications;

    HomeServiceCases(BookingService bookings, SupportCaseDirectory cases, PartnerDirectory partners, AdminGrants grants,
            CityDirectory cities, OutboxWriter outbox, HomeServiceNotifications notifications) {
        this.bookings = bookings;
        this.cases = cases;
        this.partners = partners;
        this.grants = grants;
        this.cities = cities;
        this.outbox = outbox;
        this.notifications = notifications;
    }

    @Transactional(readOnly = true)
    public List<CaseOrder> completedOrdersWithCases(UUID executor) {
        var jobs = bookings.completedHomeJobs(executor);
        var withCases = cases.homeOrdersWithCases(jobs.stream().map(job -> new HomeOrder(job.id(), job.partnerId())).toList());
        return jobs.stream().filter(job -> withCases.contains(new HomeOrder(job.id(), job.partnerId())))
                .map(job -> new CaseOrder(job.id(), job.serviceName(), job.startsAt())).toList();
    }

    @Transactional
    public OrderCaseOpened open(UUID actor, UUID order, String key, OrderCaseKind kind, OrderCaseReason reason, String description) {
        HomePhotoScope scope = bookings.lockHomeBookingForCustomerPhotos(actor, order);
        if ((kind == OrderCaseKind.WARRANTY) != (reason == OrderCaseReason.DEFECT_RETURNED)) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "ORDER_CASE_REASON_INVALID", "Choose a reason for this type of case");
        }
        // A replay of an already accepted request is judged by Support (same key, same content), not by the order's current stage.
        if (!cases.homeCaseKeyUsed(actor, key)) {
            requireEligible(reason, scope);
        }
        var opened = cases.openHomeCase(new HomeOrder(order, scope.partnerId()), scope.cityId(), actor, key, kind, reason, description);
        if (opened.created()) {
            var id = opened.item().id();
            publish("opened", id, order, scope.cityId(), OrderCaseRole.CUSTOMER, reason.name());
            notifications.toPartner(order, "DISPUTE_OPENED", id);
            notifications.toExecutor(order, "DISPUTE_OPENED", id);
        }
        return opened;
    }

    @Transactional
    public List<OrderCaseSummary> list(Actor actor, UUID order) {
        return cases.homeCases(requireAccess(actor, order).order(), actor.user());
    }

    @Transactional
    public OrderCaseDetail detail(Actor actor, UUID order, UUID caseId) {
        return cases.homeCase(requireAccess(actor, order).order(), caseId, actor.user());
    }

    @Transactional
    public OrderCaseMessage reply(Actor actor, UUID order, UUID caseId, String key, String message) {
        var scope = requireAccess(actor, order);
        var replied = cases.replyHomeCase(scope.order(), caseId, actor.user(), actor.role(), key, message);
        if (replied.created()) {
            publish("replied", caseId, order, scope.city(), actor.role(), null);
            if (actor.role() != OrderCaseRole.CUSTOMER) {
                notifications.toCustomer(order, "DISPUTE_REPLIED", caseId);
            }
            if (actor.role() != OrderCaseRole.PARTNER) {
                notifications.toPartner(order, "DISPUTE_REPLIED", caseId);
            }
            if (actor.role() != OrderCaseRole.EXECUTOR) {
                notifications.toExecutor(order, "DISPUTE_REPLIED", caseId);
            }
        }
        return replied.message();
    }

    @Transactional
    public OrderCase decide(UUID user, UUID order, UUID caseId, OrderCaseDecision decision, String note, long expectedVersion) {
        var scope = requireAccess(new Actor(user, OrderCaseRole.ADMIN, null), order);
        String text = note == null ? "" : note.strip();
        if (text.length() < 3) {
            throw new ApiException(HttpStatus.BAD_REQUEST, "ORDER_CASE_NOTE_INVALID", "Decision note must be 3-2000 characters");
        }
        var decided = cases.decideHomeCase(scope.order(), caseId, user, decision, text, expectedVersion);
        if (decided.changed()) {
            publish("resolved", caseId, order, scope.city(), OrderCaseRole.ADMIN, null);
            notifications.toCustomer(order, "DISPUTE_RESOLVED", caseId);
            notifications.toPartner(order, "DISPUTE_RESOLVED", caseId);
            notifications.toExecutor(order, "DISPUTE_RESOLVED", caseId);
        }
        return decided.item();
    }

    /** Admin queue (platform-wide grant only): summaries without contacts. Open first, oldest first. */
    @Transactional(readOnly = true)
    public List<OrderCase> queue(UUID admin, HomeCaseQuery query, int limit, int offset) {
        grants.require(admin, AdminGrants.Permission.HOME_SERVICES_OPERATIONS);
        return cases.homeCaseQueue(query, limit, offset);
    }

    @Transactional(propagation = Propagation.MANDATORY)
    public Access evidence(Actor actor, UUID order, UUID id) {
        var scope = requireAccess(actor, order);
        var item = cases.homeCaseSummary(scope.order(), id);
        boolean editable = actor.role() == OrderCaseRole.CUSTOMER && !"RESOLVED".equals(item.status());
        return new Access(Subject.CASE, id, scope.venue(), scope.order().partner(), actor.user(), false,
                actor.role() == OrderCaseRole.ADMIN, purpose -> editable && purpose == Purpose.EVIDENCE);
    }

    private CaseScope requireAccess(Actor actor, UUID order) {
        HomePhotoScope scope = switch (actor.role()) {
            case CUSTOMER -> bookings.lockHomeBookingForCustomerPhotos(actor.user(), order);
            case EXECUTOR -> bookings.lockHomeBookingForExecutorPhotos(actor.user(), order);
            case PARTNER -> {
                if (!partners.lockActiveStaffOfApprovedPartner(actor.user(), actor.partner())) {
                    throw new ApiException(HttpStatus.NOT_FOUND, "PARTNER_NOT_FOUND", "Partner not found");
                }
                yield bookings.lockHomeBookingForPartnerPhotos(actor.partner(), order);
            }
            case ADMIN -> {
                var adminScope = bookings.lockHomeBookingForAdminPhotos(order);
                grants.require(actor.user(), AdminGrants.Permission.HOME_SERVICES_OPERATIONS, new AdminGrants.Scope(
                        "HOME_SERVICES", cities.regionCode(adminScope.cityId()).orElse(null), adminScope.partnerId(), order));
                yield adminScope;
            }
        };
        return new CaseScope(new HomeOrder(order, scope.partnerId()), scope.venueId(), scope.cityId());
    }

    /** Which reason is allowed at which order stage is a Home Services rule; Support only stores the case. */
    private static void requireEligible(OrderCaseReason reason, HomePhotoScope scope) {
        String status = scope.status();
        boolean overdue = "CONFIRMED".equals(status) && scope.startsAt() != null && scope.startsAt().isBefore(OffsetDateTime.now().minusMinutes(15));
        boolean started = "IN_PROGRESS".equals(status) || "COMPLETED".equals(status);
        boolean allowed = switch (reason) {
            case NO_SHOW -> overdue;
            case SERVICE_NOT_DELIVERED -> overdue || started;
            case QUALITY, DAMAGE, CONDUCT, INCOMPLETE_WORK, UNAGREED_EXTRA_COST -> started;
            case DEFECT_RETURNED -> "COMPLETED".equals(status);
            case OTHER -> !TERMINAL.contains(status);
        };
        if (!allowed) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_CASE_NOT_ALLOWED", "This kind of case is unavailable at the current order stage");
        }
    }

    /** Past-tense facts for the notification centre (H5). Ids and enums only, no free text or contacts. */
    private void publish(String fact, UUID id, UUID order, UUID city, OrderCaseRole role, String reason) {
        var payload = new LinkedHashMap<String, Object>();
        payload.put("caseId", id);
        payload.put("bookingId", order);
        payload.put("actorRole", role.name());
        if (reason != null) {
            payload.put("reason", reason);
        }
        outbox.append(new DomainEvent("kunde.home_service_case." + fact, 1, "homeservices", "HOME_SERVICE_CASE", id, null, null, null, city, payload));
    }
}
