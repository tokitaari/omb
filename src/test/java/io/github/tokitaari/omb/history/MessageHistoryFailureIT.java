package io.github.tokitaari.omb.history;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.TestInfrastructure;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * When the bridge cannot write to the history table, it delivers each message one time and in
 * order. See docs/testing/test-catalog.md (T-372, T-373).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=hist-broken",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.histf.in",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.histf.out",
        "omb.message-history.write-timeout=1s"
})
@DirtiesContext
class MessageHistoryFailureIT {

    private static BrokerClient brokers;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MeterRegistry meters;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.histf.in");
        brokers.declareRabbitQueue("omb.histf.out");
    }

    @AfterEach
    void cleanUp() {
        jdbc.execute("ALTER TABLE IF EXISTS OMB_MESSAGE_EVENT_AWAY RENAME TO OMB_MESSAGE_EVENT");
        brokers.deleteRabbitQueue("omb.histf.in");
        brokers.deleteRabbitQueue("omb.histf.out");
        brokers.close();
    }

    private double failures() {
        return meters.get(MessageHistory.METRIC).counter().count();
    }

    @Test
    void theDeliveryContinuesWhenTheHistoryFails() throws Exception {
        List<String> expected = new ArrayList<>();
        // The table is missing: each write fails immediately.
        jdbc.execute("ALTER TABLE OMB_MESSAGE_EVENT RENAME TO OMB_MESSAGE_EVENT_AWAY");
        send(expected, 0, 20);
        await().atMost(Duration.ofSeconds(20)).until(() -> brokers.rabbitMessageCount("omb.histf.out") == 20);
        await().atMost(Duration.ofSeconds(5)).until(() -> failures() == 40);
        jdbc.execute("ALTER TABLE OMB_MESSAGE_EVENT_AWAY RENAME TO OMB_MESSAGE_EVENT");

        // The table is locked: each write hangs until the write timeout.
        try (var connection = jdbc.getDataSource().getConnection(); var statement = connection.createStatement()) {
            connection.setAutoCommit(false);
            statement.execute("LOCK TABLE OMB_MESSAGE_EVENT IN ACCESS EXCLUSIVE MODE");
            send(expected, 20, 21);
            await().atMost(Duration.ofSeconds(20)).pollInterval(Duration.ofMillis(20))
                    .until(() -> brokers.rabbitMessageCount("omb.histf.out") == 21);
            // T-373 The write of the result hangs now, but the id for the duplicate check is stored. Thus a
            // crash at this moment does not cause a duplicate.
            await().atMost(Duration.ofMillis(600)).pollInterval(Duration.ofMillis(20)).until(() -> jdbc.queryForObject(
                    "SELECT COUNT(*) FROM CAMEL_MESSAGEPROCESSED WHERE processorName = 'hist-broken' AND messageId = 'histf-20'",
                    Integer.class) == 1);
            assertThat(failures()).isEqualTo(41);
            send(expected, 21, 23);
            await().atMost(Duration.ofSeconds(20)).until(() -> brokers.rabbitMessageCount("omb.histf.out") == 23);
            await().atMost(Duration.ofSeconds(5)).until(() -> failures() == 46);
            connection.rollback();
        }

        // The history works again without a restart.
        send(expected, 23, 24);
        await().atMost(Duration.ofSeconds(20)).until(() -> jdbc.queryForObject("SELECT COUNT(*) FROM OMB_MESSAGE_EVENT"
                + " WHERE route_id = 'hist-broken' AND message_id = 'histf-23'", Integer.class) == 2);

        assertThat(brokers.receiveFromRabbit("omb.histf.out", 25, 3_000)).isEqualTo(expected);
        assertThat(brokers.rabbitMessageCount("omb.histf.in")).isZero();
        assertThat(failures()).isEqualTo(46);
    }

    private static void send(List<String> expected, int from, int to) {
        IntStream.range(from, to).forEach(i -> {
            brokers.publishBytesToRabbit("omb.histf.in", "m" + i, "histf-" + i);
            expected.add("m" + i);
        });
    }
}
