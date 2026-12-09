package io.github.tokitaari.omb.idempotency;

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
 * Processed message ids older than the retention period are deleted, so the table does not grow
 * forever. See docs/testing/test-catalog.md (T-16).
 */
@SpringBootTest(properties = "omb.idempotency.retention=7d")
class ProcessedIdCleanupIT {

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    ProcessedIdCleanup cleanup;

    @Test
    void deletesOnlyIdsOlderThanRetention() {
        Instant now = Instant.now();
        insert("cleanup-test", "old", now.minus(Duration.ofDays(8)));
        insert("cleanup-test", "recent", now.minus(Duration.ofDays(6)));

        int deleted = cleanup.deleteExpired();

        assertThat(deleted).isGreaterThanOrEqualTo(1);
        assertThat(jdbc.queryForList(
                "SELECT messageId FROM CAMEL_MESSAGEPROCESSED WHERE processorName = 'cleanup-test'", String.class))
                .containsExactly("recent");
    }

    private void insert(String processor, String id, Instant createdAt) {
        jdbc.update("INSERT INTO CAMEL_MESSAGEPROCESSED (processorName, messageId, createdAt) VALUES (?, ?, ?)",
                processor, id, Timestamp.from(createdAt));
    }
}
