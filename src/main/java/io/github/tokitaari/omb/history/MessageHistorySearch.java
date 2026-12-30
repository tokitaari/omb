package io.github.tokitaari.omb.history;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import org.postgresql.PGStatement;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Reads the message history. The result has one entry for each time that the bridge read a message.
 *
 * <p>A search must not stop a delivery, because both use the same database connections. Thus only
 * a few searches run at the same time, and the database cancels a search that is too slow.
 */
public class MessageHistorySearch {

    /** The last record about the delivery of a message. */
    public enum Result {
        /** The target accepted the message. */
        DELIVERED("delivered"),
        /** The filter of the route did not match. */
        FILTERED("filtered"),
        /** The bridge delivered the message before. */
        DUPLICATE("duplicate"),
        /** The message went to the dead-letter endpoint. */
        DEAD_LETTERED("dead-lettered"),
        /** There is no record of a result. */
        NONE("none");

        private final String value;

        Result(String value) {
            this.value = value;
        }

        /** The value in the database, in the address of the page and in the export. */
        public String value() {
            return value;
        }

        /** The result for its value. */
        public static Result of(String value) {
            for (Result result : values()) {
                if (result.value.equals(value)) {
                    return result;
                }
            }
            throw new IllegalArgumentException("unknown result " + value);
        }
    }

    /**
     * What to look for.
     *
     * @param routeId one route, or null for all routes
     * @param from    the first time
     * @param to      the time after the last one
     * @param text    a part of an id or of a file name, or null
     * @param results the results to show, empty for all
     */
    public record Query(String routeId, Instant from, Instant to, String text, Set<Result> results) {
    }

    /** The position after an entry. The next search continues there. */
    public record Cursor(Instant at, long id) {
    }

    /**
     * One message that the bridge read one time, with its result and the last action on its dead letter.
     *
     * @param position the first record that agrees with the search
     * @param received the first record of the message. Usually, this is its receipt
     * @param result   the result
     * @param outcome  the record of the result, or null
     * @param action   the last record of a resend, a deletion or an expiry, or null
     */
    public record Message(Cursor position, MessageEvent received, Result result, MessageEvent outcome, MessageEvent action) {
    }

    static final int MAX_SEARCHES = 2;
    static final int MAX_SECONDS = 15;

    private static final String COLUMNS = "%1$s.id AS %1$s_id, %1$s.at AS %1$s_at, %1$s.processing_id AS %1$s_processing_id,"
            + " %1$s.route_id AS %1$s_route_id, %1$s.event AS %1$s_event, %1$s.message_id AS %1$s_message_id,"
            + " %1$s.target_message_id AS %1$s_target_message_id, %1$s.correlation_id AS %1$s_correlation_id,"
            + " %1$s.source AS %1$s_source, %1$s.target AS %1$s_target, %1$s.size_bytes AS %1$s_size_bytes,"
            + " %1$s.attempts AS %1$s_attempts, %1$s.error AS %1$s_error, %1$s.dead_letter_id AS %1$s_dead_letter_id,"
            + " %1$s.username AS %1$s_username";
    private static final String OUTCOMES = "('delivered', 'filtered', 'duplicate', 'dead-lettered')";
    private static final String ACTIONS = "('resent', 'deleted', 'expired')";
    /** A dead letter with an action was dead-lettered, also if the record of that is missing. */
    private static final String RESULT = "COALESCE(r.event, CASE WHEN a.event IS NULL THEN 'none' ELSE 'dead-lettered' END)";

    private static final String MESSAGE_COLUMNS = "e.at AS e_at, e.id AS e_id, " + COLUMNS.formatted("b") + ", " + COLUMNS.formatted("r") + ", "
            + COLUMNS.formatted("a") + ", " + RESULT + " AS result";
    /** The first record of the message. The search can find a later one, for example for an id at the target. */
    private static final String FIRST = " JOIN LATERAL (SELECT * FROM OMB_MESSAGE_EVENT x"
            + " WHERE x.processing_id = e.processing_id AND x.route_id = e.route_id ORDER BY x.id LIMIT 1) b ON TRUE";
    /**
     * The newest result and the newest action of the message. If the records of a dead letter are
     * missing, its action has the processing id of the dead letter. On SMB shares, this is a file name.
     * Two routes can have the same one, so each query also compares the route.
     */
    private static final String RECORDS = " LEFT JOIN LATERAL (SELECT * FROM OMB_MESSAGE_EVENT x"
            + " WHERE x.processing_id = e.processing_id AND x.route_id = e.route_id AND x.event IN " + OUTCOMES + " ORDER BY x.id DESC LIMIT 1) r ON TRUE"
            + " LEFT JOIN LATERAL (SELECT * FROM OMB_MESSAGE_EVENT x"
            + " WHERE x.processing_id = e.processing_id AND x.route_id = e.route_id AND x.event IN " + ACTIONS + " ORDER BY x.id DESC LIMIT 1) a ON TRUE";

    private final JdbcTemplate jdbc;
    private final Semaphore searches = new Semaphore(MAX_SEARCHES, true);

    public MessageHistorySearch(JdbcTemplate jdbc) {
        this.jdbc = new JdbcTemplate(jdbc.getDataSource()) {
            @Override
            protected void applyStatementSettings(Statement statement) throws SQLException {
                super.applyStatementSettings(statement);
                // PostgreSQL makes a plan for each search. A plan for all values is up to 40 times slower.
                statement.unwrap(PGStatement.class).setPrepareThreshold(0);
            }
        };
        this.jdbc.setQueryTimeout(MAX_SECONDS);
    }

    /** The newest messages first, from the position of the cursor or from the newest one. */
    public List<Message> find(Query query, Cursor after, int limit) {
        List<Object> values = new ArrayList<>();
        String sql = "SELECT " + MESSAGE_COLUMNS + from(FIRST, query, after, values)
                + " ORDER BY e.at DESC, e.id DESC LIMIT ?";
        values.add(limit);
        return limited(() -> jdbc.query(sql, MessageHistorySearch::message, values.toArray()));
    }

    /** The number of messages. It stops to count at the limit. */
    public int count(Query query, int limit) {
        List<Object> values = new ArrayList<>();
        String sql = "SELECT COUNT(*) FROM (SELECT 1" + from("", query, null, values) + " LIMIT ?) found";
        values.add(limit);
        Integer count = limited(() -> jdbc.queryForObject(sql, Integer.class, values.toArray()));
        return count == null ? 0 : count;
    }

    /** All records of one message in their sequence. */
    public List<MessageEvent> events(String routeId, String processingId) {
        return limited(() -> jdbc.query("SELECT " + COLUMNS.formatted("e") + " FROM OMB_MESSAGE_EVENT e"
                + " WHERE e.processing_id = ? AND e.route_id = ? ORDER BY e.id", (rs, row) -> event(rs, "e"),
                processingId, routeId));
    }

    /**
     * Other messages with the same id: the next or the previous route, a resent dead letter, a
     * duplicate or a second delivery after a crash. The oldest one comes first.
     */
    public List<Message> related(String routeId, String processingId, int limit) {
        // The same id at the target is not sufficient, because a target can have a fixed file name.
        return limited(() -> jdbc.query("WITH own AS (SELECT message_id, target_message_id FROM OMB_MESSAGE_EVENT"
                        + " WHERE processing_id = ? AND route_id = ?), other AS ("
                        + "SELECT o.processing_id, o.route_id FROM OMB_MESSAGE_EVENT o JOIN own ON o.message_id = own.message_id"
                        + " UNION SELECT o.processing_id, o.route_id FROM OMB_MESSAGE_EVENT o JOIN own ON o.message_id = own.target_message_id"
                        + " UNION SELECT o.processing_id, o.route_id FROM OMB_MESSAGE_EVENT o JOIN own ON o.target_message_id = own.message_id)"
                        + " SELECT " + MESSAGE_COLUMNS + " FROM OMB_MESSAGE_EVENT e" + FIRST + RECORDS
                        + " WHERE (e.processing_id, e.route_id) IN (SELECT processing_id, route_id FROM other)"
                        + " AND (e.processing_id, e.route_id) <> (?, ?)"
                        + " AND NOT EXISTS (SELECT 1 FROM OMB_MESSAGE_EVENT f WHERE f.processing_id = e.processing_id"
                        + " AND f.route_id = e.route_id AND f.id < e.id) ORDER BY e.id LIMIT ?",
                MessageHistorySearch::message, processingId, routeId, processingId, routeId, limit));
    }

    /** The routes that have records, also routes that do not exist any more. */
    public List<String> routes() {
        // Goes from one route to the next one in the index. DISTINCT reads all records.
        return limited(() -> jdbc.queryForList("WITH RECURSIVE route(id) AS ("
                + "(SELECT route_id FROM OMB_MESSAGE_EVENT ORDER BY route_id LIMIT 1) UNION ALL"
                + " SELECT (SELECT e.route_id FROM OMB_MESSAGE_EVENT e WHERE e.route_id > route.id"
                + " ORDER BY e.route_id LIMIT 1) FROM route WHERE route.id IS NOT NULL)"
                + " SELECT id FROM route WHERE id IS NOT NULL", String.class));
    }

    /** One row for each message: its first record that agrees with the search. */
    private static String from(String join, Query query, Cursor after, List<Object> values) {
        StringBuilder sql = new StringBuilder(" FROM OMB_MESSAGE_EVENT e").append(join).append(RECORDS).append(" WHERE ");
        sql.append(conditions("e", query, values));
        if (query.results().equals(Set.of(Result.NONE))) {
            // Such a message has only the record of its receipt.
            sql.append(" AND e.event = 'received' AND NOT EXISTS (SELECT 1 FROM OMB_MESSAGE_EVENT s"
                    + " WHERE s.processing_id = e.processing_id AND s.route_id = e.route_id AND s.event <> 'received')");
        } else {
            // OFFSET 0 keeps this a lookup for each row. A join reads all records for each page.
            sql.append(" AND NOT EXISTS (SELECT 1 FROM OMB_MESSAGE_EVENT f WHERE f.processing_id = e.processing_id"
                    + " AND f.route_id = e.route_id AND f.id < e.id AND ").append(conditions("f", query, values)).append(" OFFSET 0)");
        }
        if (after != null) {
            sql.append(" AND e.at <= ? AND (e.at, e.id) < (?, ?)");
            values.add(Timestamp.from(after.at()));
            values.add(Timestamp.from(after.at()));
            values.add(after.id());
        }
        if (!query.results().isEmpty()) {
            sql.append(" AND ").append(RESULT).append(" IN (")
                    .append(String.join(", ", Collections.nCopies(query.results().size(), "?"))).append(")");
            query.results().forEach(result -> values.add(result.value()));
            if (!query.results().contains(Result.NONE)) {
                candidates(sql, query, values);
            }
        }
        return sql.toString();
    }

    /** Finds rare results quickly: only messages that have a record with one of the results. */
    private static void candidates(StringBuilder sql, Query query, List<Object> values) {
        List<String> events = new ArrayList<>(query.results().stream().map(Result::value).toList());
        if (query.results().contains(Result.DEAD_LETTERED)) {
            // The record of the dead letter itself can be missing.
            events.addAll(List.of("resent", "deleted", "expired"));
        }
        sql.append(" AND (e.processing_id, e.route_id) IN (SELECT s.processing_id, s.route_id FROM OMB_MESSAGE_EVENT s"
                + " WHERE s.event IN (")
                .append(String.join(", ", Collections.nCopies(events.size(), "?"))).append(")");
        values.addAll(events);
        if (query.routeId() != null) {
            sql.append(" AND s.route_id = ?");
            values.add(query.routeId());
        }
        sql.append(")");
    }

    private static String conditions(String alias, Query query, List<Object> values) {
        StringBuilder sql = new StringBuilder("%1$s.at >= ? AND %1$s.at < ?");
        values.add(Timestamp.from(query.from()));
        values.add(Timestamp.from(query.to()));
        if (query.routeId() != null) {
            sql.append(" AND %1$s.route_id = ?");
            values.add(query.routeId());
        }
        if (query.text() != null) {
            sql.append(" AND (%1$s.message_id ILIKE ? OR %1$s.target_message_id ILIKE ?"
                    + " OR %1$s.correlation_id ILIKE ? OR %1$s.dead_letter_id ILIKE ?)");
            // The characters % and _ have no special meaning for the user.
            String pattern = "%" + query.text().replace("\\", "\\\\").replace("%", "\\%")
                    .replace("_", "\\_") + "%";
            values.addAll(Collections.nCopies(4, pattern));
        }
        return sql.toString().formatted(alias);
    }

    private <T> T limited(Supplier<T> search) {
        try {
            if (!searches.tryAcquire(MAX_SECONDS, TimeUnit.SECONDS)) {
                throw new QueryTimeoutException("other searches of the message history still run");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new QueryTimeoutException("interrupted", e);
        }
        try {
            return search.get();
        } finally {
            searches.release();
        }
    }

    private static Message message(ResultSet rs, int row) throws SQLException {
        return new Message(new Cursor(rs.getTimestamp("e_at").toInstant(), rs.getLong("e_id")), event(rs, "b"), Result.of(rs.getString("result")),
                event(rs, "r"), event(rs, "a"));
    }

    private static MessageEvent event(ResultSet rs, String alias) throws SQLException {
        Timestamp at = rs.getTimestamp(alias + "_at");
        if (at == null) {
            return null;
        }
        return new MessageEvent(at.toInstant(), rs.getString(alias + "_processing_id"), rs.getString(alias + "_route_id"),
                MessageEvent.Type.of(rs.getString(alias + "_event")), rs.getString(alias + "_message_id"),
                rs.getString(alias + "_target_message_id"), rs.getString(alias + "_correlation_id"),
                rs.getString(alias + "_source"), rs.getString(alias + "_target"),
                rs.getObject(alias + "_size_bytes", Long.class), rs.getObject(alias + "_attempts", Integer.class),
                rs.getString(alias + "_error"), rs.getString(alias + "_dead_letter_id"), rs.getString(alias + "_username"));
    }
}
