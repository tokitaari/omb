package io.github.tokitaari.omb.ui;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

import org.springframework.jdbc.core.JdbcTemplate;

/** Records logins and every change made in the web UI, in table OMB_AUDIT_LOG. */
public class AuditLog {

    public record Entry(long id, Instant at, String username, String action, String routeId, String target,
            String outcome, String detail) {
    }

    private final JdbcTemplate jdbc;

    public AuditLog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public void record(String username, String action, String routeId, String target, boolean ok, String detail) {
        jdbc.update("INSERT INTO OMB_AUDIT_LOG (at, username, action, route_id, target, outcome, detail) "
                        + "VALUES (?, ?, ?, ?, ?, ?, ?)",
                Timestamp.from(Instant.now()), cut(username, 255), action, routeId, cut(target, 255),
                ok ? "ok" : "failed", cut(detail, 1000));
    }

    /** The newest entries first. */
    public List<Entry> recent(int limit) {
        return jdbc.query("SELECT id, at, username, action, route_id, target, outcome, detail FROM OMB_AUDIT_LOG "
                        + "ORDER BY id DESC LIMIT ?",
                (rs, row) -> new Entry(rs.getLong("id"), rs.getTimestamp("at").toInstant(), rs.getString("username"),
                        rs.getString("action"), rs.getString("route_id"), rs.getString("target"),
                        rs.getString("outcome"), rs.getString("detail")),
                limit);
    }

    private static String cut(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
