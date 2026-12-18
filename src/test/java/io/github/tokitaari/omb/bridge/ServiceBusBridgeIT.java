package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import com.azure.messaging.servicebus.ServiceBusClientBuilder;
import com.azure.messaging.servicebus.ServiceBusMessage;
import com.azure.messaging.servicebus.ServiceBusReceivedMessage;
import com.azure.messaging.servicebus.ServiceBusReceiverClient;
import com.azure.messaging.servicebus.ServiceBusSenderClient;
import com.azure.messaging.servicebus.ServiceBusSessionReceiverClient;
import com.azure.messaging.servicebus.models.ServiceBusReceiveMode;
import com.azure.messaging.servicebus.models.SubQueue;
import io.github.tokitaari.omb.config.ConfigCodec;
import io.github.tokitaari.omb.config.ConfigFormat;
import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.configstore.ConnectionTester;
import io.github.tokitaari.omb.config.EndpointType;
import io.github.tokitaari.omb.config.ServiceBusConnection;
import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.ServiceBusInfrastructure;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.apache.camel.Exchange;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.support.DefaultExchange;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Routes from and to the Azure Service Bus emulator. The tests cover queues, a topic subscription
 * and sessions, the order, and the lock renewal while a route retries. They also cover the source
 * message id as MessageId, and the connection test.
 * See docs/testing/test-catalog.md (T-77).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=sb-to-rabbit",
        "omb.routes[0].source.type=servicebus",
        "omb.routes[0].source.connection=test",
        "omb.routes[0].source.queue=sb.in",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.sb.from-queue",

        "omb.routes[1].id=rabbit-to-sb",
        "omb.routes[1].source.type=rabbitmq",
        "omb.routes[1].source.queue=omb.sb.to-queue",
        "omb.routes[1].target.type=servicebus",
        "omb.routes[1].target.connection=test",
        "omb.routes[1].target.queue=sb.out",

        "omb.routes[2].id=topic-to-sessions",
        "omb.routes[2].source.type=servicebus",
        "omb.routes[2].source.connection=test",
        "omb.routes[2].source.topic=sb.topic",
        "omb.routes[2].source.subscription=omb",
        "omb.routes[2].target.type=servicebus",
        "omb.routes[2].target.connection=test",
        "omb.routes[2].target.queue=sb.session.out",
        "omb.routes[2].target.sessions=true",

        "omb.routes[3].id=sessions-to-rabbit",
        "omb.routes[3].source.type=servicebus",
        "omb.routes[3].source.connection=test",
        "omb.routes[3].source.queue=sb.session.in",
        "omb.routes[3].source.sessions=true",
        "omb.routes[3].target.type=rabbitmq",
        "omb.routes[3].target.queue=omb.sb.from-sessions",

        // sb.lock has a 5 s lock; the target queue is missing at first, so the route retries for longer.
        "omb.routes[4].id=lock-to-rabbit",
        "omb.routes[4].source.type=servicebus",
        "omb.routes[4].source.connection=test",
        "omb.routes[4].source.queue=sb.lock",
        "omb.routes[4].target.type=rabbitmq",
        "omb.routes[4].target.queue=omb.sb.late",
        "omb.routes[4].redelivery.initial-delay=1s",
        "omb.routes[4].redelivery.max-delay=2s"
})
@DirtiesContext
class ServiceBusBridgeIT {

    private static BrokerClient brokers;
    private static ServiceBusClientBuilder serviceBus;

    @Autowired
    ConnectionTester connectionTester;

    @Autowired
    org.apache.camel.CamelContext camel;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
        ServiceBusInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        for (String queue : List.of("omb.sb.from-queue", "omb.sb.to-queue", "omb.sb.from-sessions")) {
            brokers.declareRabbitQueue(queue);
        }
        brokers.deleteRabbitQueue("omb.sb.late");
        serviceBus = new ServiceBusClientBuilder().connectionString(ServiceBusInfrastructure.connectionString());
    }

    @AfterAll
    static void cleanUp() {
        for (String queue : List.of("omb.sb.from-queue", "omb.sb.to-queue", "omb.sb.from-sessions", "omb.sb.late")) {
            brokers.deleteRabbitQueue(queue);
        }
        brokers.close();
    }

    /** T-218: the Service Bus routes use the component that gives back a message received during a stop. */
    @Test
    void serviceBusSourcesUseTheReleasingComponent() {
        assertThat(camel.getComponent("azure-servicebus")).isInstanceOf(ReleasingServiceBusComponent.class);
        assertThat(camel.getRoutes()).filteredOn(route -> route.getEndpoint().getEndpointUri().startsWith("azure-servicebus"))
                .isNotEmpty()
                .allSatisfy(route -> assertThat(route.getConsumer())
                        .isInstanceOf(ReleasingServiceBusComponent.ReleasingConsumer.class));
    }

    @Test
    void queueMessagesAreForwardedInOrderAndCompleted() {
        List<String> sent = IntStream.range(0, 30).mapToObj(i -> "queue-" + i).toList();
        try (ServiceBusSenderClient sender = serviceBus.sender().queueName("sb.in").buildClient()) {
            sent.forEach(body -> sender.sendMessage(new ServiceBusMessage(body)));
        }

        assertThat(brokers.receiveFromRabbit("omb.sb.from-queue", 30, 30_000)).containsExactlyElementsOf(sent);
        // The bridge completes the source message after the exchange is finished. This can be a short
        // time after RabbitMQ has the copy. Thus wait a short time, and do not peek immediately.
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(() -> assertThat(peek("sb.in")).as("completed, not left in the queue").isEmpty());
    }

    @Test
    void messagesSentToServiceBusCarryTheSourceIdAsMessageIdAndKeepOrder() {
        List<String> sent = IntStream.range(0, 20).mapToObj(i -> "to-sb-" + i).toList();
        for (int i = 0; i < sent.size(); i++) {
            brokers.publishBytesToRabbit("omb.sb.to-queue", sent.get(i), "rabbit-id-" + i);
        }

        List<ServiceBusReceivedMessage> received = receive("sb.out", 20);

        assertThat(received).extracting(m -> m.getBody().toString()).containsExactlyElementsOf(sent);
        assertThat(received).extracting(ServiceBusReceivedMessage::getMessageId)
                .containsExactlyElementsOf(IntStream.range(0, 20).mapToObj(i -> "rabbit-id-" + i).toList());
        assertThat(received.get(0).getApplicationProperties())
                .containsEntry(ServiceBusSender.SOURCE_MESSAGE_ID, "rabbit-id-0");
        assertThat(received.get(0).getContentType()).isEqualTo("application/octet-stream");
    }

    @Test
    void duplicateDetectionDropsAMessageTheBridgeSendsTwice() {
        // For example after a crash between the send and the acknowledgement of the source: the bridge sends the same source id again.
        EndpointDefinition target = new EndpointDefinition(EndpointType.SERVICEBUS, "sb.out", null, null, null,
                "test", null, null, null, null, null, null, null, null);
        ServiceBusConnection connection = new ServiceBusConnection(ServiceBusInfrastructure.connectionString(), null);
        try (ServiceBusSender sender = new ServiceBusSender()) {
            for (String[] message : new String[][] {{"first copy", "dup-1"}, {"second copy", "dup-1"}, {"after", "dup-2"}}) {
                Exchange exchange = new DefaultExchange(new DefaultCamelContext());
                exchange.getMessage().setBody(message[0]);
                sender.send(exchange, connection, target, message[1], "test");
            }
        }

        List<ServiceBusReceivedMessage> received = receive("sb.out", 3);

        assertThat(received).extracting(m -> m.getBody().toString()).containsExactly("first copy", "after");
    }

    @Test
    void topicSubscriptionFeedsASessionQueueWithTheRouteIdAsSession() {
        List<String> sent = IntStream.range(0, 10).mapToObj(i -> "topic-" + i).toList();
        try (ServiceBusSenderClient sender = serviceBus.sender().topicName("sb.topic").buildClient()) {
            sent.forEach(body -> sender.sendMessage(new ServiceBusMessage(body)));
        }

        try (ServiceBusSessionReceiverClient sessions = serviceBus.sessionReceiver().queueName("sb.session.out")
                .receiveMode(ServiceBusReceiveMode.RECEIVE_AND_DELETE).buildClient();
                ServiceBusReceiverClient session = sessions.acceptSession("topic-to-sessions")) {
            List<String> received = new ArrayList<>();
            long deadline = System.currentTimeMillis() + 30_000;
            while (received.size() < sent.size() && System.currentTimeMillis() < deadline) {
                session.receiveMessages(10, Duration.ofSeconds(2))
                        .forEach(m -> received.add(m.getBody().toString()));
            }
            assertThat(received).containsExactlyElementsOf(sent);
        }
    }

    @Test
    void sessionSourceKeepsTheOrderWithinEachSession() {
        try (ServiceBusSenderClient sender = serviceBus.sender().queueName("sb.session.in").buildClient()) {
            for (int i = 0; i < 10; i++) {
                for (String session : List.of("a", "b")) {
                    sender.sendMessage(new ServiceBusMessage(session + "-" + i).setSessionId(session));
                }
            }
        }

        List<String> received = brokers.receiveFromRabbit("omb.sb.from-sessions", 20, 30_000);

        assertThat(received).hasSize(20);
        for (String session : List.of("a", "b")) {
            assertThat(received.stream().filter(body -> body.startsWith(session + "-")).toList())
                    .containsExactlyElementsOf(IntStream.range(0, 10).mapToObj(i -> session + "-" + i).toList());
        }
    }

    @Test
    void theLockIsRenewedWhileTheRouteRetriesSoTheMessageIsDeliveredOnceAndInOrder() throws Exception {
        try (ServiceBusSenderClient sender = serviceBus.sender().queueName("sb.lock").buildClient()) {
            sender.sendMessage(new ServiceBusMessage("late-1"));
            sender.sendMessage(new ServiceBusMessage("late-2"));
        }

        // Retries for three lock durations: without renewal, Service Bus delivers the message again.
        Thread.sleep(15_000);
        brokers.declareRabbitQueue("omb.sb.late");

        assertThat(brokers.receiveFromRabbit("omb.sb.late", 3, 15_000)).containsExactly("late-1", "late-2");
        try (ServiceBusReceiverClient receiver = serviceBus.receiver().queueName("sb.lock").buildClient()) {
            assertThat(receiver.peekMessage()).as("completed, not left in the queue").isNull();
        }
        // sb.lock allows one delivery: if the lock expired, Service Bus moved the message to the dead-letter queue.
        try (ServiceBusReceiverClient deadLetters = serviceBus.receiver().queueName("sb.lock")
                .subQueue(SubQueue.DEAD_LETTER_QUEUE).buildClient()) {
            assertThat(deadLetters.peekMessage()).as("lock kept, so no second delivery").isNull();
        }
    }

    @Test
    void connectionTestReadsAndWritesServiceBusEntitiesWithoutTakingMessages() {
        try (ServiceBusSenderClient sender = serviceBus.sender().queueName("sb.session.out").buildClient()) {
            sender.sendMessage(new ServiceBusMessage("waiting").setSessionId("ct"));
        }
        OmbProperties config = new ConfigCodec().read("""
                omb:
                  servicebus:
                    test: {connection-string: "%s"}
                    unreachable: {connection-string: "Endpoint=sb://localhost:1;SharedAccessKeyName=k;SharedAccessKey=s;UseDevelopmentEmulator=true;"}
                  routes:
                    - id: queue
                      source: {type: servicebus, connection: test, queue: sb.in}
                      target: {type: servicebus, connection: test, topic: sb.topic}
                    - id: sessions
                      source: {type: servicebus, connection: test, queue: sb.session.out, sessions: true}
                      target: {type: servicebus, connection: test, queue: sb.missing}
                    - id: subscription
                      source: {type: servicebus, connection: test, topic: sb.topic, subscription: missing}
                      target: {type: servicebus, connection: test, queue: sb.session.in, sessions: true}
                    - id: unreachable
                      source: {type: servicebus, connection: unreachable, queue: sb.session.in, sessions: true}
                      target: {type: servicebus, connection: test, queue: sb.out}
                """.formatted(ServiceBusInfrastructure.connectionString()), ConfigFormat.YAML).config();

        List<ConnectionTester.Check> checks = connectionTester.test(config);

        assertThat(checks).extracting(c -> c.route() + " " + c.role() + " " + c.ok()).containsExactly(
                "queue source true", "queue target true",
                "sessions source true", "sessions target false",
                "subscription source false", "subscription target true",
                "unreachable source false", "unreachable target true");
        assertThat(checks.get(0).detail()).isEqualTo("queue sb.in can be read");
        assertThat(checks.get(1).detail()).isEqualTo("topic sb.topic can be written");
        assertThat(checks.get(2).detail()).startsWith("queue sb.session.out can be read (sessions");
        assertThat(checks.get(3).detail()).contains("sb.missing");
        assertThat(checks.get(3).endpoint()).isEqualTo("servicebus:test:sb.missing");
        // Not answering is no "no session waiting".
        assertThat(checks.get(6).detail()).doesNotContain("can be read");
        // The session was only peeked: its message is still there.
        try (ServiceBusSessionReceiverClient sessions = serviceBus.sessionReceiver().queueName("sb.session.out")
                .receiveMode(ServiceBusReceiveMode.RECEIVE_AND_DELETE).buildClient();
                ServiceBusReceiverClient session = sessions.acceptSession("ct")) {
            assertThat(session.receiveMessages(1, Duration.ofSeconds(5)).stream().map(m -> m.getBody().toString()))
                    .containsExactly("waiting");
        }
    }

    private static List<ServiceBusReceivedMessage> peek(String queue) {
        try (ServiceBusReceiverClient receiver = serviceBus.receiver().queueName(queue).buildClient()) {
            ServiceBusReceivedMessage message = receiver.peekMessage();
            return message == null ? List.of() : List.of(message);
        }
    }

    private static List<ServiceBusReceivedMessage> receive(String queue, int count) {
        List<ServiceBusReceivedMessage> received = new ArrayList<>();
        try (ServiceBusReceiverClient receiver = serviceBus.receiver().queueName(queue)
                .receiveMode(ServiceBusReceiveMode.RECEIVE_AND_DELETE).buildClient()) {
            long deadline = System.currentTimeMillis() + 30_000;
            while (received.size() < count && System.currentTimeMillis() < deadline) {
                receiver.receiveMessages(count - received.size(), Duration.ofSeconds(2)).forEach(received::add);
            }
        }
        return received;
    }
}
