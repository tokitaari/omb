package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.IntStream;

import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Route RabbitMQ queue {@code omb.in} to IBM MQ {@code DEV.OMB.OUT} without filter or transformer.
 * See docs/testing/test-catalog.md (T-09).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=rabbit-to-mq",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.in",
        "omb.routes[0].target.type=ibmmq",
        "omb.routes[0].target.queue=DEV.OMB.OUT"
})
@DirtiesContext
class RabbitMqToIbmMqBridgeIT {

    private static BrokerClient brokers;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        // Runs before the Spring context starts, so the source queue exists when the route starts consuming.
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.in");
        brokers.drainMq("DEV.OMB.OUT");
    }

    @AfterAll
    static void cleanUp() {
        brokers.deleteRabbitQueue("omb.in");
        brokers.close();
    }

    @Test
    void forwardsAllMessagesUnchangedAndInOrder() {
        List<String> sent = IntStream.range(0, 50).mapToObj(i -> "message-" + i).toList();

        sent.forEach(body -> brokers.publishToRabbit("omb.in", body));

        assertThat(brokers.receiveFromMq("DEV.OMB.OUT", 50, 30_000)).containsExactlyElementsOf(sent);
        // The bridge consumes omb.in as an exclusive consumer, so the test counts the messages instead of consuming.
        assertThat(brokers.rabbitMessageCount("omb.in")).isZero();
    }
}
