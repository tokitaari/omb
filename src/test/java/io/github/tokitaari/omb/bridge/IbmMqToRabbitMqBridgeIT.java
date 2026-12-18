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
 * Route IBM MQ {@code DEV.OMB.IN} to RabbitMQ queue {@code omb.out} with a filter and a transformer.
 * See docs/testing/test-catalog.md (T-06, T-07, T-08).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=mq-to-rabbit",
        "omb.routes[0].source.type=ibmmq",
        "omb.routes[0].source.queue=DEV.OMB.IN",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.out",
        "omb.routes[0].filter=${body} startsWith 'keep'",
        "omb.routes[0].transform=${body.toUpperCase()}"
})
@DirtiesContext
class IbmMqToRabbitMqBridgeIT {

    private static BrokerClient brokers;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void declareTarget() {
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.out");
    }

    @AfterAll
    static void cleanUp() {
        brokers.deleteRabbitQueue("omb.out");
        brokers.close();
    }

    @Test
    void forwardsAllMessagesTransformedAndInOrder() {
        List<String> sent = IntStream.range(0, 50).mapToObj(i -> "keep-" + i).toList();

        sent.forEach(body -> brokers.putToMq("DEV.OMB.IN", body));

        List<String> received = brokers.receiveFromRabbit("omb.out", 50, 30_000);
        assertThat(received).containsExactlyElementsOf(sent.stream().map(String::toUpperCase).toList());
    }

    @Test
    void dropsMessagesRejectedByTheFilter() {
        brokers.putToMq("DEV.OMB.IN", "drop-me");
        brokers.putToMq("DEV.OMB.IN", "keep-marker");

        // The order stays the same. Thus, when the marker is there, a message that was not dropped is there before it.
        assertThat(brokers.receiveFromRabbit("omb.out", 2, 5_000)).containsExactly("KEEP-MARKER");
        assertThat(brokers.receiveFromMq("DEV.OMB.IN", 1, 500)).isEmpty();
    }
}
