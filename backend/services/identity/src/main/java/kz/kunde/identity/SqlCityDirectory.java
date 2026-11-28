package kz.kunde.identity;

import java.util.Optional;
import java.util.UUID;
import kz.kunde.platform.placement.CityDirectory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

@Component
class SqlCityDirectory implements CityDirectory {
    private final JdbcTemplate db;

    SqlCityDirectory(JdbcTemplate db) {
        this.db = db;
    }

    @Override
    public Optional<String> regionCode(UUID cityId) {
        if (cityId == null) {
            return Optional.empty();
        }
        return db.query("select upper(code collate \"C\") from serviceability.cities where id = ?",
                (rs, n) -> rs.getString(1), cityId).stream().findFirst();
    }
}
