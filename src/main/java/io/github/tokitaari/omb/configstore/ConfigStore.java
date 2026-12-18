package io.github.tokitaari.omb.configstore;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Configuration versions in table OMB_CONFIG_VERSION. Versions are never changed or deleted;
 * exactly one is active.
 */
public class ConfigStore {

    /** A stored version without its content. */
    public record VersionInfo(long version, Instant createdAt, String createdBy, String comment, boolean active) {
    }

    /** A stored version with its content (canonical YAML) and the diff to the version it replaced. */
    public record Version(VersionInfo info, String content, String diff) {
    }

    private static final String COLUMNS = "version, created_at, created_by, comment, active";

    private final JdbcTemplate jdbc;

    public ConfigStore(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** The active version, if the database has one. */
    public Optional<Version> active() {
        return jdbc.query("SELECT " + COLUMNS + ", content, diff FROM OMB_CONFIG_VERSION WHERE active",
                (rs, row) -> version(rs)).stream().findFirst();
    }

    /** The version with this number, if it exists. */
    public Optional<Version> find(long version) {
        return jdbc.query("SELECT " + COLUMNS + ", content, diff FROM OMB_CONFIG_VERSION WHERE version = ?",
                (rs, row) -> version(rs), version).stream().findFirst();
    }

    /** All versions, newest first. */
    public List<VersionInfo> list() {
        return jdbc.query("SELECT " + COLUMNS + " FROM OMB_CONFIG_VERSION ORDER BY version DESC",
                (rs, row) -> info(rs));
    }

    /** Stores a new version and makes it the active one, in one transaction. */
    public long save(String content, String createdBy, String comment, String diff) {
        return jdbc.execute((ConnectionCallback<Long>) connection -> {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                try (PreparedStatement others = connection.prepareStatement(
                        "UPDATE OMB_CONFIG_VERSION SET active = FALSE WHERE active")) {
                    others.executeUpdate();
                }
                long version = insert(connection, content, createdBy, comment, diff);
                connection.commit();
                return version;
            } catch (SQLException | RuntimeException e) {
                connection.rollback();
                throw e;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        });
    }

    private static long insert(Connection connection, String content, String createdBy, String comment, String diff)
            throws SQLException {
        try (PreparedStatement insert = connection.prepareStatement("INSERT INTO OMB_CONFIG_VERSION "
                + "(created_at, created_by, comment, content, diff, active) VALUES (?, ?, ?, ?, ?, TRUE) "
                + "RETURNING version")) {
            insert.setTimestamp(1, Timestamp.from(Instant.now()));
            insert.setString(2, cut(createdBy, 255));
            insert.setString(3, cut(comment, 1000));
            insert.setString(4, content);
            insert.setString(5, diff);
            try (ResultSet rs = insert.executeQuery()) {
                rs.next();
                return rs.getLong(1);
            }
        }
    }

    private static Version version(ResultSet rs) throws SQLException {
        return new Version(info(rs), rs.getString("content"), rs.getString("diff"));
    }

    private static VersionInfo info(ResultSet rs) throws SQLException {
        return new VersionInfo(rs.getLong("version"), rs.getTimestamp("created_at").toInstant(),
                rs.getString("created_by"), rs.getString("comment"), rs.getBoolean("active"));
    }

    private static String cut(String value, int max) {
        return value == null || value.length() <= max ? value : value.substring(0, max);
    }
}
