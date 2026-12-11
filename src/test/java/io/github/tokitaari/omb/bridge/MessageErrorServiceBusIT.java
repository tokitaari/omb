package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import com.azure.messaging.servicebus.ServiceBusClientBuilder;
import com.azure.messaging.servicebus.ServiceBusReceiverClient;
import com.azure.messaging.servicebus.models.ServiceBusReceiveMode;
import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.ServiceBusInfrastructure;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A message larger than Service Bus accepts is parked after one attempt, and the next message is
 * delivered. See docs/testing/test-catalog.md (T-108).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=me-sb",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.me.sb.in",
        "omb.routes[0].target.type=servicebus",
        "omb.routes[0].target.connection=test",
        "omb.routes[0].target.queue=sb.me.out",
        "omb.routes[0].redelivery.max-redeliveries=5",
        "omb.routes[0].redelivery.initial-delay=10s",
        "omb.routes[0].dead-letter.type=rabbitmq",
        "omb.routes[0].dead-letter.queue=omb.me.sb.dlq"
})
@DirtiesContext
class MessageErrorServiceBusIT {

    private static BrokerClient brokers;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
        ServiceBusInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.me.sb.in");
        brokers.declareRabbitQueue("omb.me.sb.dlq");
    }

    @AfterAll
    static void cleanUp() {
        brokers.deleteRabbitQueue("omb.me.sb.in");
        brokers.deleteRabbitQueue("omb.me.sb.dlq");
        brokers.close();
    }

    @Test
    void aMessageTooLargeForServiceBusIsParkedAtOnce() {
        // The standard tier, which the emulator follows, takes 256 KB per message.
        brokers.publishToRabbit("omb.me.sb.in", "x".repeat(400 * 1024));
        brokers.publishToRabbit("omb.me.sb.in", "small");

        BrokerClient.ReceivedMessage parked = brokers.receiveFromRabbitWithHeaders("omb.me.sb.dlq", 8_000);
        assertThat(parked).isNotNull();
        assertThat(parked.headers()).containsEntry("ombDeadLetterAttempts", "1")
                .containsEntry("ombDeadLetterKind", "message-error");
        try (ServiceBusReceiverClient receiver = new ServiceBusClientBuilder()
                .connectionString(ServiceBusInfrastructure.connectionString()).receiver().queueName("sb.me.out")
                .receiveMode(ServiceBusReceiveMode.RECEIVE_AND_DELETE).buildClient()) {
            List<String> received = new ArrayList<>();
            receiver.receiveMessages(1, Duration.ofSeconds(10)).forEach(m -> received.add(m.getBody().toString()));
            assertThat(received).containsExactly("small");
        }
    }
}
