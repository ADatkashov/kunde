package kz.kunde.homeservices;

import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.Semaphore;
import java.util.function.Supplier;
import kz.kunde.homeservices.HomeServicePhotos.Access;
import kz.kunde.homeservices.HomeServicePhotos.Photo;
import kz.kunde.homeservices.HomeServicePhotos.Purpose;
import kz.kunde.platform.ApiException;
import kz.kunde.platform.FeatureToggles;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.oauth2.jwt.Jwt;

final class HomeServicePhotoControllerSupport {
    // The dimensions bound each decoded image. The permits bound aggregate decoding memory.
    private static final Semaphore ACTIVE_UPLOADS = new Semaphore(2);

    private HomeServicePhotoControllerSupport() {}

    static UUID actor(Jwt principal, FeatureToggles toggles) {
        if (!toggles.enabled(FeatureToggles.Feature.HOME_SERVICES)) {
            throw new ApiException(HttpStatus.NOT_FOUND, "HOME_SERVICES_DISABLED", "Home Services is unavailable");
        }
        try {
            return UUID.fromString(principal.getSubject());
        } catch (IllegalArgumentException | NullPointerException invalid) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Access is not allowed");
        }
    }

    static Photo upload(HomeServicePhotos photos, Supplier<Access> authorize, Purpose purpose, UUID idempotencyKey,
            HttpServletRequest request) throws IOException {
        photos.requireAccess(authorize);
        if (request.getContentLengthLong() > HomeServicePhotoNormalizer.MAX_BYTES) {
            throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "PHOTO_TOO_LARGE", "The photo exceeds the size limit");
        }
        if (!ACTIVE_UPLOADS.tryAcquire()) {
            throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "PHOTO_PROCESSING_BUSY", "Retry the upload shortly");
        }
        try {
            MediaType mediaType = MediaType.parseMediaType(request.getContentType());
            var input = HomeServicePhotoNormalizer.normalize(request.getInputStream(),
                    mediaType.getType() + "/" + mediaType.getSubtype());
            return photos.upload(authorize, purpose, idempotencyKey, input);
        } finally {
            ACTIVE_UPLOADS.release();
        }
    }
}
