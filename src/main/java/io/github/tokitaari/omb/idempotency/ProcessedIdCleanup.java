package io.github.tokitaari.omb.idempotency;

import java.sql.Timestamp;
import java.time.Instant;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;

/** Deletes processed message ids older than the configured retention. */
public class ProcessedIdCleanup {

    private static final Logger LOG = LoggerFactory.getLogger(ProcessedIdCleanup.class);

    private final JdbcTemplate jdbc;
    private final IdempotencyProperties properties;

    public ProcessedIdCleanup(JdbcTemplate jdbc, IdempotencyProperties properties) {
        this.jdbc = jdbc;
        this.properties = properties;
    }

    /** Deletes processed message ids that are older than the retention. Returns the number of deleted ids. */
    @Scheduled(fixedDelayString = "${omb.idempotency.cleanup-interval:1h}",
            initialDelayString = "${omb.idempotency.cleanup-interval:1h}")
    public int deleteExpired() {
        Timestamp cutoff = Timestamp.from(Instant.now().minus(properties.retention()));
        int deleted = jdbc.update("DELETE FROM CAMEL_MESSAGEPROCESSED WHERE createdAt < ?", cutoff);
        LOG.info("Deleted {} processed message ids older than {}", deleted, properties.retention());
        return deleted;
    }
}
