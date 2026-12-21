package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A message can arrive again with the same source message id, for example after a crash between
 * delivery and acknowledgement. The bridge delivers it only one time. PostgreSQL stores the processed
 * ids, so this also works after restarts. See docs/testing/test-catalog.md (T-14, T-15, T-256).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=dedup",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.dedup",
        "omb.routes[0].target.type=ibmmq",
        "omb.routes[0].target.queue=DEV.OMB.DEDUP"
})
@DirtiesContext
class DuplicateDetectionIT {

    private static BrokerClient brokers;

    @Autowired
    JdbcTemplate jdbc;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.dedup");
        brokers.drainMq("DEV.OMB.DEDUP");
    }

    @AfterAll
    static void cleanUp() {
        brokers.deleteRabbitQueue("omb.dedup");
        brokers.close();
    }

    @Test
    void deliversEachSourceMessageIdOnlyOnceAndStoresItPersistently() {
        brokers.publishBytesToRabbit("omb.dedup", "first", "id-1");
        brokers.publishBytesToRabbit("omb.dedup", "duplicate of first", "id-1");
        brokers.publishBytesToRabbit("omb.dedup", "second", "id-2");

        assertThat(brokers.receiveFromMq("DEV.OMB.DEDUP", 3, 10_000)).containsExactly("first", "second");
        assertThat(jdbc.queryForList(
                "SELECT messageId FROM CAMEL_MESSAGEPROCESSED WHERE processorName = 'dedup' ORDER BY messageId",
                String.class)).containsExactly("id-1", "id-2");
    }

    @Test
    void messagesWithoutIdAreNeverTreatedAsDuplicates() {
        brokers.publishBytesToRabbit("omb.dedup", "no id", null);
        brokers.publishBytesToRabbit("omb.dedup", "no id", null);

        assertThat(brokers.receiveFromMq("DEV.OMB.DEDUP", 3, 5_000)).containsExactly("no id", "no id");
    }

    @Test
    void aMessageWithoutIdButWithTheSourceMessageIdHeaderIsDeliveredOnlyOnce() {
        brokers.publishBytesToRabbitWithSourceId("omb.dedup", "from an older bridge", "file:a.txt:1:2");
        brokers.publishBytesToRabbitWithSourceId("omb.dedup", "copy from an older bridge", "file:a.txt:1:2");
        brokers.publishBytesToRabbit("omb.dedup", "after", "id-3");

        assertThat(brokers.receiveFromMq("DEV.OMB.DEDUP", 3, 10_000))
                .containsExactly("from an older bridge", "after");
    }
}
