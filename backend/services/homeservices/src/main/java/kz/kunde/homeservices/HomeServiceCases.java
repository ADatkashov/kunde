package kz.kunde.homeservices;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;
import kz.kunde.booking.BookingService;
import kz.kunde.booking.BookingService.HomePhotoScope;
import kz.kunde.homeservices.HomeServicePhotos.Access;
import kz.kunde.homeservices.HomeServicePhotos.Purpose;
import kz.kunde.homeservices.HomeServicePhotos.Subject;
import kz.kunde.platform.ApiException;
import kz.kunde.platform.authz.AdminGrants;
import kz.kunde.platform.partner.PartnerDirectory;
import kz.kunde.platform.placement.CityDirectory;
import kz.kunde.platform.support.SupportCaseDirectory;
import kz.kunde.platform.support.SupportCaseDirectory.HomeOrder;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCase;
import kz.kunde.platform.support.SupportCaseDirectory.OrderCaseDecision;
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

@Service
@ConditionalOnProperty(name = "app.booking.enabled", havingValue = "true")
class HomeServiceCases {
    record Actor(UUID user, OrderCaseRole role, UUID partner) {}
    record CaseOrder(UUID id, String serviceName, OffsetDateTime startsAt) {}
    private record CaseScope(HomeOrder order, UUID venue) {}

    private final BookingService bookings;
    private final SupportCaseDirectory cases;
    private final PartnerDirectory partners;
    private final AdminGrants grants;
    private final CityDirectory cities;

    HomeServiceCases(BookingService bookings, SupportCaseDirectory cases, PartnerDirectory partners, AdminGrants grants,
            CityDirectory cities) {
        this.bookings = bookings;
        this.cases = cases;
        this.partners = partners;
        this.grants = grants;
        this.cities = cities;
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
        if (kind == OrderCaseKind.WARRANTY && !"COMPLETED".equals(scope.status())) {
            throw new ApiException(HttpStatus.CONFLICT, "ORDER_NOT_COMPLETED", "Warranty claims are for completed orders");
        }
        return cases.openHomeCase(new HomeOrder(order, scope.partnerId()), actor, key, kind, reason, description);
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
        return cases.replyHomeCase(requireAccess(actor, order).order(), caseId, actor.user(), actor.role(), key, message);
    }

    @Transactional
    public OrderCase decide(UUID user, UUID order, UUID caseId, OrderCaseDecision decision, String note) {
        var scope = requireAccess(new Actor(user, OrderCaseRole.ADMIN, null), order);
        return cases.decideHomeCase(scope.order(), caseId, user, decision, note);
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
        return new CaseScope(new HomeOrder(order, scope.partnerId()), scope.venueId());
    }
}
