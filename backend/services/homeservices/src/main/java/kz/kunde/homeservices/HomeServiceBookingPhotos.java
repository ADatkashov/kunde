package kz.kunde.homeservices;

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
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

@Service
// Order access rules are shared with disputes, so this bean does not depend on the photo storage switch.
@ConditionalOnProperty(name = {"app.home-services.enabled", "app.booking.enabled"}, havingValue = "true")
class HomeServiceBookingPhotos {
    enum Role { CUSTOMER, EXECUTOR, PARTNER, ADMIN }
    record Actor(UUID user, Role role, UUID partner) {}

    private final BookingService bookings;
    private final JdbcTemplate db;
    private final PartnerDirectory partners;
    private final AdminGrants admins;
    private final CityDirectory cities;

    HomeServiceBookingPhotos(BookingService bookings, JdbcTemplate db, PartnerDirectory partners, AdminGrants admins, CityDirectory cities) {
        this.bookings = bookings;
        this.db = db;
        this.partners = partners;
        this.admins = admins;
        this.cities = cities;
    }

    Access authorize(Actor actor, UUID booking) {
        HomePhotoScope scope = lockScope(actor, booking);
        return new Access(Subject.BOOKING, booking, scope.venueId(), scope.partnerId(), actor.user(), false,
                actor.role() == Role.ADMIN, purpose -> editable(actor, booking, scope, purpose));
    }

    HomePhotoScope lockScope(Actor actor, UUID booking) {
        return switch (actor.role()) {
            case CUSTOMER -> bookings.lockHomeBookingForCustomerPhotos(actor.user(), booking);
            case EXECUTOR -> bookings.lockHomeBookingForExecutorPhotos(actor.user(), booking);
            case PARTNER -> {
                if (!partners.lockActiveStaffOfApprovedPartner(actor.user(), actor.partner())) {
                    throw new ApiException(HttpStatus.NOT_FOUND, "PARTNER_NOT_FOUND", "Partner not found");
                }
                yield bookings.lockHomeBookingForPartnerPhotos(actor.partner(), booking);
            }
            case ADMIN -> {
                HomePhotoScope scope = bookings.lockHomeBookingForAdminPhotos(booking);
                admins.require(actor.user(), AdminGrants.Permission.HOME_SERVICES_OPERATIONS, new AdminGrants.Scope(
                        "HOME_SERVICES", cities.regionCode(scope.cityId()).orElse(null), scope.partnerId(), booking));
                yield scope;
            }
        };
    }

    private boolean editable(Actor actor, UUID booking, HomePhotoScope scope, Purpose purpose) {
        return switch (actor.role()) {
            case CUSTOMER -> purpose == Purpose.PROBLEM && List.of("PENDING", "CONFIRMED").contains(scope.status());
            case EXECUTOR -> switch (purpose) {
                case PROBLEM, GALLERY, REVIEW, EVIDENCE -> false;
                case BEFORE -> "CONFIRMED".equals(scope.status()) && Boolean.TRUE.equals(db.queryForObject("""
                        select exists(select 1 from marketplace.home_service_visits where booking_id = ? and stage = 'ARRIVED')
                        """, Boolean.class, booking));
                case AFTER, EXTRA -> "IN_PROGRESS".equals(scope.status());
            };
            case PARTNER, ADMIN -> false;
        };
    }
}
