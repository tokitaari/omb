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
 * A message that its target cannot accept yet must not be lost. The bridge continues to retry and
 * delivers it when the target is available. See docs/testing/test-catalog.md (T-10).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=late-target",
        "omb.routes[0].source.type=ibmmq",
        "omb.routes[0].source.queue=DEV.OMB.LATE",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.late",
        "omb.routes[0].redelivery.initial-delay=200ms",
        "omb.routes[0].redelivery.max-delay=500ms"
})
@DirtiesContext
class GuaranteedDeliveryIT {

    private static BrokerClient brokers;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void ensureTargetIsMissing() {
        brokers = new BrokerClient();
        brokers.deleteRabbitQueue("omb.late");
    }

    @AfterAll
    static void cleanUp() {
        brokers.deleteRabbitQueue("omb.late");
        brokers.close();
    }

    @Test
    void messageIsDeliveredOnceTheTargetBecomesAvailable() throws InterruptedException {
        brokers.putToMq("DEV.OMB.LATE", "must not be lost");

        // RabbitMQ silently drops unroutable messages unless the publisher insists on routing.
        Thread.sleep(3_000);
        brokers.declareRabbitQueue("omb.late");

        assertThat(brokers.receiveFromRabbit("omb.late", 2, 10_000)).containsExactly("must not be lost");
    }
}
