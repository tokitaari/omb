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

    /** Logger of the audit trail; route it to its own appender or index if needed. */
    private static final org.slf4j.Logger AUDIT = org.slf4j.LoggerFactory.getLogger("omb.audit");

    private final JdbcTemplate jdbc;

    public AuditLog(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Writes an entry to the audit log table and to the logger {@code omb.audit}. */
    public void record(String username, String action, String routeId, String target, boolean ok, String detail) {
        // Also one log line per entry, so a log collector can forward the audit trail to a SIEM. With
        // structured logging (logging.structured.format.console=ecs) the key-value pairs become fields.
        AUDIT.atInfo().setMessage("{} {} {}{}{}{}")
                .addArgument(username).addArgument(action).addArgument(ok ? "ok" : "failed")
                .addArgument(routeId == null ? "" : " route=" + routeId)
                .addArgument(target == null ? "" : " target=" + target)
                .addArgument(detail == null ? "" : ": " + detail)
                .addKeyValue("omb.audit.user", username).addKeyValue("omb.audit.action", action)
                .addKeyValue("omb.audit.outcome", ok ? "ok" : "failed")
                .addKeyValue("omb.audit.route", routeId).addKeyValue("omb.audit.target", target)
                .log();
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
