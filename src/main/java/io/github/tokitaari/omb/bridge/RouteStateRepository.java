package io.github.tokitaari.omb.bridge;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;

/** Remembers which routes an operator stopped, so they stay stopped across restarts. */
public class RouteStateRepository {

    private final JdbcTemplate jdbc;

    public RouteStateRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Whether an operator stopped the route. A stopped route stays stopped after a restart. */
    public boolean isStopped(String routeId) {
        List<Boolean> stopped = jdbc.queryForList(
                "SELECT stopped FROM OMB_ROUTE_STATE WHERE route_id = ?", Boolean.class, routeId);
        return !stopped.isEmpty() && Boolean.TRUE.equals(stopped.get(0));
    }

    /** Stores whether the route is stopped, and who changed it. */
    public void save(String routeId, boolean stopped, String username) {
        Timestamp now = Timestamp.from(Instant.now());
        int updated = jdbc.update("UPDATE OMB_ROUTE_STATE SET stopped = ?, changed_at = ?, changed_by = ? WHERE route_id = ?",
                stopped, now, username, routeId);
        if (updated == 0) {
            jdbc.update("INSERT INTO OMB_ROUTE_STATE (route_id, stopped, changed_at, changed_by) VALUES (?, ?, ?, ?)",
                    routeId, stopped, now, username);
        }
    }
}
