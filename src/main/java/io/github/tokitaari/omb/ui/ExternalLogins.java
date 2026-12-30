package io.github.tokitaari.omb.ui;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The last login of each user of the identity provider (table OMB_EXTERNAL_LOGIN), with the roles and
 * groups that the bridge read. Admins see there why a user has a role or no role.
 */
public class ExternalLogins {

    private static final Logger LOG = LoggerFactory.getLogger(ExternalLogins.class);

    /**
     * @param groups     the values of the configured claims
     * @param incomplete whether the identity provider left out groups, because there are too many
     */
    public record Login(String provider, String subject, String username, List<String> groups, boolean incomplete, Instant at) {
    }

    private final JdbcTemplate jdbc;

    public ExternalLogins(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** Stores the login in place of the last one of this user. A failure does not stop the login. */
    public void record(String provider, String subject, String username, List<String> groups, boolean incomplete) {
        try {
            jdbc.update("INSERT INTO OMB_EXTERNAL_LOGIN (provider, subject, username, groups_read, incomplete, at)"
                            + " VALUES (?, ?, ?, ?, ?, ?) ON CONFLICT (provider, subject) DO UPDATE SET username = EXCLUDED.username,"
                            + " groups_read = EXCLUDED.groups_read, incomplete = EXCLUDED.incomplete, at = EXCLUDED.at",
                    cut(provider, 100), cut(subject, 255), cut(username, 255), groups.toArray(String[]::new), incomplete,
                    Timestamp.from(Instant.now()));
        } catch (DataAccessException e) {
            LOG.warn("Cannot store the login of an external user: {}", e.getMessage());
        }
    }

    /** The newest logins first. */
    public List<Login> recent(int limit) {
        return jdbc.query("SELECT provider, subject, username, groups_read, incomplete, at FROM OMB_EXTERNAL_LOGIN"
                        + " ORDER BY at DESC LIMIT ?",
                (rs, row) -> new Login(rs.getString("provider"), rs.getString("subject"), rs.getString("username"),
                        List.of((String[]) rs.getArray("groups_read").getArray()), rs.getBoolean("incomplete"),
                        rs.getTimestamp("at").toInstant()),
                limit);
    }

    /** Removes a user from the list. The next login adds the user again. */
    public void remove(String provider, String subject) {
        jdbc.update("DELETE FROM OMB_EXTERNAL_LOGIN WHERE provider = ? AND subject = ?", provider, subject);
    }

    private static String cut(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }
}
