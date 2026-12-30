package io.github.tokitaari.omb.history;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;

import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Records older than the retention are deleted, in more than one batch if necessary.
 * See docs/testing/test-catalog.md (T-367).
 */
@SpringBootTest
class MessageHistoryCleanupIT {

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MessageHistoryCleanup cleanup;

    @Test
    void deletesOnlyRecordsOlderThanTheRetention() {
        int old = MessageHistoryCleanup.BATCH + 5;
        insert("old", Instant.now().minus(Duration.ofDays(91)), old);
        insert("recent", Instant.now().minus(Duration.ofDays(89)), 3);

        assertThat(cleanup.deleteExpired()).isGreaterThanOrEqualTo(old);

        assertThat(jdbc.queryForList("SELECT DISTINCT event FROM OMB_MESSAGE_EVENT WHERE route_id = 'hist-cleanup'",
                String.class)).containsExactly("recent");
        assertThat(cleanup.deleteExpired()).isZero();
    }

    private void insert(String event, Instant at, int count) {
        jdbc.update("INSERT INTO OMB_MESSAGE_EVENT (at, processing_id, route_id, event)"
                + " SELECT ?, 'p' || n, 'hist-cleanup', ? FROM generate_series(1, ?) n", Timestamp.from(at), event, count);
    }
}
