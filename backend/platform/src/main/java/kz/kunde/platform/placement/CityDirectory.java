package kz.kunde.platform.placement;

import java.util.Optional;
import java.util.UUID;

/** Lookup of the city code used by scoped administrative grants. */
public interface CityDirectory {
    Optional<String> regionCode(UUID cityId);
}
