package io.github.tokitaari.omb.deadletter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;

import com.azure.messaging.servicebus.ServiceBusClientBuilder;
import com.azure.messaging.servicebus.ServiceBusMessage;
import com.azure.messaging.servicebus.ServiceBusSenderClient;
import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.ServiceBusInfrastructure;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Two routes share the Service Bus queue sb.dlq.shared for their dead letters. When the bridge takes
 * the dead letter of one route, it defers the messages of the other route on the way. They are
 * still in the list of their own route, and you can still resend and delete them.
 * See docs/testing/test-catalog.md (T-101).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=sb-shared-a",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.sbsh.a.in",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.sbsh.a.out",
        "omb.routes[0].redelivery.max-redeliveries=0",
        "omb.routes[0].dead-letter.type=servicebus",
        "omb.routes[0].dead-letter.connection=test",
        "omb.routes[0].dead-letter.queue=sb.dlq.shared",
        "omb.routes[1].id=sb-shared-b",
        "omb.routes[1].source.type=rabbitmq",
        "omb.routes[1].source.queue=omb.sbsh.b.in",
        "omb.routes[1].target.type=rabbitmq",
        "omb.routes[1].target.queue=omb.sbsh.b.out",
        "omb.routes[1].redelivery.max-redeliveries=0",
        "omb.routes[1].dead-letter.type=servicebus",
        "omb.routes[1].dead-letter.connection=test",
        "omb.routes[1].dead-letter.queue=sb.dlq.shared"
})
@DirtiesContext
class SharedServiceBusDeadLetterIT {

    private static final List<String> QUEUES = List.of("omb.sbsh.a.in", "omb.sbsh.b.in");
    private static final List<String> MISSING = List.of("omb.sbsh.a.out", "omb.sbsh.b.out");

    private static BrokerClient brokers;

    @Autowired
    DeadLetterService deadLetters;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
        ServiceBusInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        QUEUES.forEach(brokers::declareRabbitQueue);
        MISSING.forEach(brokers::deleteRabbitQueue);
    }

    @AfterAll
    static void cleanUp() {
        QUEUES.forEach(brokers::deleteRabbitQueue);
        MISSING.forEach(brokers::deleteRabbitQueue);
        brokers.close();
    }

    @Test
    void eachRouteTakesOnlyItsOwnDeadLettersFromTheSharedQueue() {
        try (ServiceBusSenderClient sender = new ServiceBusClientBuilder()
                .connectionString(ServiceBusInfrastructure.connectionString())
                .sender().queueName("sb.dlq.shared").buildClient()) {
            sender.sendMessage(new ServiceBusMessage("put there by hand"));
        }
        // Interleaved: b1, a1, b2, a2.
        park("sb-shared-b", "b1", 1);
        park("sb-shared-a", "a1", 1);
        park("sb-shared-b", "b2", 2);
        park("sb-shared-a", "a2", 2);

        assertThat(deadLetters.sharedWith("sb-shared-a")).containsExactly("sb-shared-b");
        assertThat(deadLetters.unassigned("sb-shared-a")).isEqualTo(1);
        List<DeadLetter> a = deadLetters.list("sb-shared-a", 10);
        List<DeadLetter> b = deadLetters.list("sb-shared-b", 10);
        assertThat(a).extracting(DeadLetter::bodyText).containsExactly("a1", "a2");
        assertThat(b).extracting(DeadLetter::bodyText).containsExactly("b1", "b2");
        assertThatThrownBy(() -> deadLetters.delete("sb-shared-a", b.get(0).id(), "test"))
                .isInstanceOf(DeadLetterNotFoundException.class);

        // Taking a2 passes the stray message, b1, a1 and b2, which are set aside but stay listed.
        deadLetters.delete("sb-shared-a", a.get(1).id(), "test");
        assertThat(deadLetters.list("sb-shared-a", 10)).extracting(DeadLetter::bodyText).containsExactly("a1");
        assertThat(deadLetters.list("sb-shared-b", 10)).extracting(DeadLetter::bodyText).containsExactly("b1", "b2");

        // b2 was set aside by route a and is now resent by route b.
        brokers.declareRabbitQueue("omb.sbsh.b.out");
        deadLetters.resend("sb-shared-b", b.get(1).id(), "test");
        assertThat(brokers.receiveFromRabbit("omb.sbsh.b.out", 2, 10_000)).containsExactly("b2");
        deadLetters.delete("sb-shared-b", b.get(0).id(), "test");
        deadLetters.delete("sb-shared-a", a.get(0).id(), "test");

        assertThat(deadLetters.list("sb-shared-a", 10)).isEmpty();
        assertThat(deadLetters.list("sb-shared-b", 10)).isEmpty();
        assertThat(deadLetters.unassigned("sb-shared-b")).isEqualTo(1);
    }

    private void park(String route, String body, int expected) {
        brokers.publishToRabbit(route.equals("sb-shared-a") ? "omb.sbsh.a.in" : "omb.sbsh.b.in", body);
        await().atMost(Duration.ofSeconds(30)).until(() -> deadLetters.list(route, 10).size() == expected);
    }
}
