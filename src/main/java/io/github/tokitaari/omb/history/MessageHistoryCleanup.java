package io.github.tokitaari.omb.history;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Deletes records of the message history that are older than the retention. It also runs when the
 * history is off, so old records do not stay.
 */
public class MessageHistoryCleanup {

    private static final Logger LOG = LoggerFactory.getLogger(MessageHistoryCleanup.class);

    /** Many small deletions do not lock the table for a long time, for example after a shorter retention. */
    static final int BATCH = 10_000;

    private final JdbcTemplate jdbc;
    private final MessageHistoryProperties properties;
    private final Clock clock;

    public MessageHistoryCleanup(JdbcTemplate jdbc, MessageHistoryProperties properties, Clock clock) {
        this.jdbc = jdbc;
        this.properties = properties;
        this.clock = clock;
    }

    /** Deletes the records that are older than the retention. Returns the number of deleted records. */
    @Scheduled(fixedDelayString = "${omb.message-history.cleanup-interval:1h}",
            initialDelayString = "${omb.message-history.cleanup-interval:1h}")
    public int deleteExpired() {
        Timestamp cutoff = Timestamp.from(Instant.now(clock).minus(properties.retention()));
        int total = 0;
        int deleted;
        do {
            deleted = jdbc.update("DELETE FROM OMB_MESSAGE_EVENT WHERE id IN"
                    + " (SELECT id FROM OMB_MESSAGE_EVENT WHERE at < ? ORDER BY at LIMIT ?)", cutoff, BATCH);
            total += deleted;
        } while (deleted == BATCH);
        if (total > 0) {
            LOG.info("Deleted {} records of the message history older than {}", total, properties.retention());
        }
        return total;
    }
}
