package io.github.tokitaari.omb.deadletter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import com.azure.messaging.servicebus.ServiceBusClientBuilder;
import com.azure.messaging.servicebus.ServiceBusMessage;
import com.azure.messaging.servicebus.ServiceBusReceivedMessage;
import com.azure.messaging.servicebus.ServiceBusReceiverClient;
import com.azure.messaging.servicebus.ServiceBusSenderClient;
import com.azure.messaging.servicebus.ServiceBusSessionReceiverClient;
import com.azure.messaging.servicebus.models.ServiceBusReceiveMode;
import com.azure.messaging.servicebus.models.SubQueue;
import io.github.tokitaari.omb.bridge.DeadLetterDetails;
import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.ServiceBusInfrastructure;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.apache.camel.CamelContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Service Bus dead letters. The bridge parks them in a Service Bus queue with their failure details.
 * The tests list, delete, resend and expire them. The bridge resends dead letters of Service Bus
 * sources to the source, with their session. See docs/testing/test-catalog.md (T-79).
 */
@SpringBootTest(properties = {
        // RabbitMQ source, missing target, dead letters in Service Bus queue sb.dlq.
        "omb.routes[0].id=to-sb-dlq",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.sbdl.in",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.sbdl.out",
        "omb.routes[0].redelivery.max-redeliveries=0",
        "omb.routes[0].dead-letter.type=servicebus",
        "omb.routes[0].dead-letter.connection=test",
        "omb.routes[0].dead-letter.queue=sb.dlq",
        // Service Bus queue source, dead letters in RabbitMQ, resent to the Service Bus queue.
        "omb.routes[1].id=from-sb",
        "omb.routes[1].source.type=servicebus",
        "omb.routes[1].source.connection=test",
        "omb.routes[1].source.queue=sb.dl.src",
        "omb.routes[1].target.type=rabbitmq",
        "omb.routes[1].target.queue=omb.sbdl.from-sb",
        "omb.routes[1].redelivery.max-redeliveries=0",
        "omb.routes[1].dead-letter.type=rabbitmq",
        "omb.routes[1].dead-letter.queue=omb.sbdl.dlq",
        // Topic source: a resend goes to each subscription, so the bridge refuses it; retention 3 s.
        "omb.routes[2].id=from-topic",
        "omb.routes[2].source.type=servicebus",
        "omb.routes[2].source.connection=test",
        "omb.routes[2].source.topic=sb.topic.dl",
        "omb.routes[2].source.subscription=omb",
        "omb.routes[2].target.type=rabbitmq",
        "omb.routes[2].target.queue=omb.sbdl.from-topic",
        "omb.routes[2].redelivery.max-redeliveries=0",
        "omb.routes[2].dead-letter.type=servicebus",
        "omb.routes[2].dead-letter.connection=test",
        "omb.routes[2].dead-letter.queue=sb.dlq.topic",
        "omb.routes[2].dead-letter.retention=3s",
        // Session source: the session id travels with the dead letter and back.
        "omb.routes[3].id=from-session",
        "omb.routes[3].source.type=servicebus",
        "omb.routes[3].source.connection=test",
        "omb.routes[3].source.queue=sb.session.dl",
        "omb.routes[3].source.sessions=true",
        "omb.routes[3].target.type=rabbitmq",
        "omb.routes[3].target.queue=omb.sbdl.from-session",
        "omb.routes[3].redelivery.max-redeliveries=0",
        "omb.routes[3].dead-letter.type=rabbitmq",
        "omb.routes[3].dead-letter.queue=omb.sbdl.session-dlq"
})
@DirtiesContext
class ServiceBusDeadLetterIT {

    private static BrokerClient brokers;
    private static ServiceBusClientBuilder serviceBus;

    @Autowired
    DeadLetterService deadLetters;

    @Autowired
    CamelContext camel;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
        ServiceBusInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        for (String queue : List.of("omb.sbdl.in", "omb.sbdl.dlq", "omb.sbdl.session-dlq")) {
            brokers.declareRabbitQueue(queue);
        }
        for (String queue : List.of("omb.sbdl.out", "omb.sbdl.from-sb", "omb.sbdl.from-topic", "omb.sbdl.from-session")) {
            brokers.deleteRabbitQueue(queue);
        }
        serviceBus = new ServiceBusClientBuilder().connectionString(ServiceBusInfrastructure.connectionString());
    }

    @AfterAll
    static void cleanUp() {
        for (String queue : List.of("omb.sbdl.in", "omb.sbdl.dlq", "omb.sbdl.session-dlq", "omb.sbdl.out",
                "omb.sbdl.from-sb", "omb.sbdl.from-topic", "omb.sbdl.from-session")) {
            brokers.deleteRabbitQueue(queue);
        }
        brokers.close();
    }

    @Test
    void serviceBusDeadLettersCanBeListedDeletedAndResentWithoutUsingUpDeliveries() {
        List<String> bodies = List.of("dl-1", "dl-2", "dl-3", "dl-4", "dl-5");
        bodies.forEach(body -> brokers.publishToRabbit("omb.sbdl.in", body));

        await().atMost(Duration.ofSeconds(30)).until(() -> deadLetters.list("to-sb-dlq", 10).size() == 5);
        List<DeadLetter> parked = deadLetters.list("to-sb-dlq", 10);
        assertThat(parked).extracting(DeadLetter::bodyText).containsExactlyElementsOf(bodies);
        DeadLetter first = parked.get(0);
        assertThat(first.id()).isEqualTo(first.headers().get(DeadLetterDetails.ID));
        assertThat(first.headers()).containsEntry(DeadLetterDetails.ROUTE, "to-sb-dlq")
                .containsKey(DeadLetterDetails.REASON);
        assertThat(first.text()).isTrue();
        assertThat(first.parkedAt()).isBetween(Instant.now().minusSeconds(60), Instant.now());
        // Listing leaves everything in place.
        assertThat(deadLetters.list("to-sb-dlq", 2)).extracting(DeadLetter::bodyText).containsExactly("dl-1", "dl-2");

        // Taking from the middle, again from the middle, then a message set aside by the first take.
        deadLetters.delete("to-sb-dlq", parked.get(2).id(), "test");
        deadLetters.delete("to-sb-dlq", parked.get(3).id(), "test");
        deadLetters.delete("to-sb-dlq", parked.get(0).id(), "test");
        assertThat(deadLetters.list("to-sb-dlq", 10)).extracting(DeadLetter::bodyText).containsExactly("dl-2", "dl-5");
        assertThatThrownBy(() -> deadLetters.delete("to-sb-dlq", parked.get(2).id(), "test"))
                .isInstanceOf(DeadLetterNotFoundException.class);

        // sb.dlq allows two deliveries. The takes above must not use them up (they passed dl-2 three
        // times). If they did, Service Bus moved dl-2 to its own dead-letter queue.
        assertThat(serviceBusDeadLetterQueue("sb.dlq")).as("nothing moved by Service Bus itself").isEmpty();

        // Resent to RabbitMQ, the message fails again and is parked again under a new id.
        String resentId = deadLetters.list("to-sb-dlq", 10).get(0).id();
        deadLetters.resend("to-sb-dlq", resentId, "test");
        await().atMost(Duration.ofSeconds(30)).until(() -> deadLetters.list("to-sb-dlq", 10).size() == 2
                && deadLetters.list("to-sb-dlq", 10).get(1).bodyText().equals("dl-2"));
        assertThat(deadLetters.list("to-sb-dlq", 10).get(1).id()).isNotEqualTo(resentId);
    }

    @Test
    void deadLettersOfAServiceBusSourceAreResentToTheQueue() {
        try (ServiceBusSenderClient sender = serviceBus.sender().queueName("sb.dl.src").buildClient()) {
            sender.sendMessage(new ServiceBusMessage("from sb"));
        }
        await().atMost(Duration.ofSeconds(30)).until(() -> deadLetters.list("from-sb", 10).size() == 1);

        brokers.declareRabbitQueue("omb.sbdl.from-sb");
        deadLetters.resend("from-sb", deadLetters.list("from-sb", 10).get(0).id(), "test");

        assertThat(brokers.receiveFromRabbit("omb.sbdl.from-sb", 1, 30_000)).containsExactly("from sb");
        assertThat(deadLetters.list("from-sb", 10)).isEmpty();
    }

    @Test
    void resendToATopicIsRefusedAndServiceBusDeadLettersExpire() throws Exception {
        try (ServiceBusSenderClient sender = serviceBus.sender().topicName("sb.topic.dl").buildClient()) {
            sender.sendMessage(new ServiceBusMessage("topic message"));
        }
        await().atMost(Duration.ofSeconds(30)).until(() -> deadLetters.list("from-topic", 10).size() == 1);
        String id = deadLetters.list("from-topic", 10).get(0).id();

        assertThatThrownBy(() -> deadLetters.resend("from-topic", id, "test"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("topic");
        assertThat(deadLetters.list("from-topic", 10)).hasSize(1);

        Thread.sleep(3_500);
        assertThat(deadLetters.expire("from-topic", Instant.now().minusSeconds(3))).isEqualTo(1);
        assertThat(deadLetters.list("from-topic", 10)).isEmpty();
    }

    @Test
    void theSessionIdTravelsWithTheDeadLetterAndBackToTheSource() throws Exception {
        try (ServiceBusSenderClient sender = serviceBus.sender().queueName("sb.session.dl").buildClient()) {
            sender.sendMessage(new ServiceBusMessage("in session").setSessionId("customer-42"));
        }
        await().atMost(Duration.ofSeconds(30)).until(() -> deadLetters.list("from-session", 10).size() == 1);
        DeadLetter deadLetter = deadLetters.list("from-session", 10).get(0);
        assertThat(deadLetter.headers()).containsEntry(DeadLetterDetails.SESSION_ID, "customer-42");

        // Stop the route, so the resent message stays in the source queue and can be inspected.
        camel.getRouteController().stopRoute("from-session");
        deadLetters.resend("from-session", deadLetter.id(), "test");

        try (ServiceBusSessionReceiverClient sessions = serviceBus.sessionReceiver().queueName("sb.session.dl")
                .receiveMode(ServiceBusReceiveMode.RECEIVE_AND_DELETE).buildClient();
                ServiceBusReceiverClient session = sessions.acceptSession("customer-42")) {
            List<String> received = new ArrayList<>();
            session.receiveMessages(1, Duration.ofSeconds(10)).forEach(m -> received.add(m.getBody().toString()));
            assertThat(received).containsExactly("in session");
        }
    }

    private static List<ServiceBusReceivedMessage> serviceBusDeadLetterQueue(String queue) {
        try (ServiceBusReceiverClient receiver = serviceBus.receiver().queueName(queue)
                .subQueue(SubQueue.DEAD_LETTER_QUEUE).buildClient()) {
            List<ServiceBusReceivedMessage> messages = new ArrayList<>();
            receiver.peekMessages(10).forEach(messages::add);
            return messages;
        }
    }
}
