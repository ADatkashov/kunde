package kz.kunde.homeservices;

import java.util.Objects;
import java.util.UUID;
import kz.kunde.booking.BookingService;
import kz.kunde.homeservices.HomeServiceOffers.Status;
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
@ConditionalOnProperty(name = {"app.home-services.enabled", "app.home-services.photos.enabled", "app.booking.enabled"}, havingValue = "true")
class HomeServiceCatalogPhotos {
    enum Viewer { PUBLIC, AUTHOR, PARTNER_READ, PARTNER_WRITE, ADMIN }
    private record Review(UUID venue, UUID partner, UUID owner, String status) {}

    private final HomeServiceOffers offers;
    private final BookingService bookings;
    private final JdbcTemplate db;
    private final PartnerDirectory partners;
    private final AdminGrants admins;
    private final CityDirectory cities;

    HomeServiceCatalogPhotos(HomeServiceOffers offers, BookingService bookings, JdbcTemplate db, PartnerDirectory partners,
            AdminGrants admins, CityDirectory cities) {
        this.offers = offers;
        this.bookings = bookings;
        this.db = db;
        this.partners = partners;
        this.admins = admins;
        this.cities = cities;
    }

    Access offer(UUID actor, UUID id, Viewer viewer, UUID partner) {
        if ((viewer == Viewer.PARTNER_WRITE && !partners.lockCatalogManager(actor, partner))
                || (viewer == Viewer.PARTNER_READ && !partners.lockActiveStaffOfApprovedPartner(actor, partner))) {
            throw notFound();
        }
        var offer = offers.lockPhotoOffer(id);
        var venue = bookings.lockHomePhotoVenue(offer.venue());
        switch (viewer) {
            case PUBLIC -> {
                if (offer.status() != Status.PUBLISHED || offer.partner() == null
                        || !partners.approvedPartnerIds().contains(offer.partner())) {
                    throw notFound();
                }
            }
            case PARTNER_READ, PARTNER_WRITE -> {
                if (!partner.equals(offer.partner())) {
                    throw notFound();
                }
            }
            case ADMIN -> requireAdmin(actor, id, offer.partner(), venue.city(), AdminGrants.Permission.HOME_SERVICES_CATALOG);
            default -> throw notFound();
        }
        return new Access(Subject.OFFER, id, offer.venue(), offer.partner(), actor, viewer == Viewer.PUBLIC,
                viewer == Viewer.ADMIN, purpose -> viewer == Viewer.PARTNER_WRITE && purpose == Purpose.GALLERY);
    }

    Access review(UUID actor, UUID id, Viewer viewer) {
        var review = db.query("""
                select venue_id, partner_id, user_id, status from marketplace.home_service_reviews where id = ? for update
                """, (rs, n) -> new Review(rs.getObject(1, UUID.class), rs.getObject(2, UUID.class), rs.getObject(3, UUID.class),
                rs.getString(4)), id).stream().findFirst().orElseThrow(HomeServiceCatalogPhotos::notFound);
        var venue = bookings.lockHomePhotoVenue(review.venue());
        if (!Objects.equals(venue.partner(), review.partner())) {
            throw notFound();
        }
        switch (viewer) {
            case PUBLIC -> {
                if (!"PUBLISHED".equals(review.status())) {
                    throw notFound();
                }
            }
            case AUTHOR -> {
                if (!review.owner().equals(actor)) {
                    throw notFound();
                }
            }
            case ADMIN -> requireAdmin(actor, id, review.partner(), venue.city(), AdminGrants.Permission.HOME_SERVICES_OPERATIONS);
            default -> throw notFound();
        }
        return new Access(Subject.REVIEW, id, review.venue(), review.partner(), actor, viewer == Viewer.PUBLIC,
                viewer == Viewer.ADMIN, purpose -> viewer == Viewer.AUTHOR && purpose == Purpose.REVIEW);
    }

    private void requireAdmin(UUID actor, UUID subject, UUID partner, UUID city, AdminGrants.Permission permission) {
        admins.require(actor, permission, new AdminGrants.Scope("HOME_SERVICES", cities.regionCode(city).orElse(null), partner, subject));
    }

    private static ApiException notFound() {
        return new ApiException(HttpStatus.NOT_FOUND, "PHOTO_SUBJECT_NOT_FOUND", "Photo subject not found");
    }
}
