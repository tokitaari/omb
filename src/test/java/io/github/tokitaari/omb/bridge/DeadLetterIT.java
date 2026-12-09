package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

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
 * A message that keeps failing is parked unchanged in the dead-letter queue after the configured
 * attempts, and the messages behind it keep flowing. See docs/testing/test-catalog.md (T-11).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=poison",
        "omb.routes[0].source.type=ibmmq",
        "omb.routes[0].source.queue=DEV.OMB.POISON",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.poison",
        // Fails for bodies shorter than 6 characters.
        "omb.routes[0].transform=${body.substring(6)}",
        "omb.routes[0].redelivery.max-redeliveries=2",
        "omb.routes[0].redelivery.initial-delay=100ms",
        "omb.routes[0].dead-letter.type=ibmmq",
        "omb.routes[0].dead-letter.queue=DEV.OMB.DLQ"
})
@DirtiesContext
class DeadLetterIT {

    private static BrokerClient brokers;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.poison");
        brokers.drainMq("DEV.OMB.DLQ");
    }

    @AfterAll
    static void cleanUp() {
        brokers.deleteRabbitQueue("omb.poison");
        brokers.close();
    }

    @Test
    void poisonMessageGoesToDeadLetterQueueAndFollowingMessagesAreDelivered() {
        brokers.putToMq("DEV.OMB.POISON", "bad");
        brokers.putToMq("DEV.OMB.POISON", "hello world");

        assertThat(brokers.receiveFromRabbit("omb.poison", 2, 10_000)).containsExactly("world");
        assertThat(brokers.receiveFromMq("DEV.OMB.DLQ", 2, 2_000)).containsExactly("bad");
    }
}
