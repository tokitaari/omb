package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.azure.messaging.servicebus.ServiceBusClientBuilder;
import com.azure.messaging.servicebus.ServiceBusMessage;
import com.azure.messaging.servicebus.ServiceBusReceivedMessage;
import com.azure.messaging.servicebus.ServiceBusReceiverClient;
import com.azure.messaging.servicebus.ServiceBusSenderClient;
import io.github.tokitaari.omb.support.ServiceBusInfrastructure;
import org.apache.camel.CamelContext;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.impl.DefaultCamelContext;
import org.junit.jupiter.api.Test;

/**
 * A Service Bus message that a route receives while it stops goes back to the queue immediately.
 * <p>
 * Camel holds a message that arrives during the graceful stop. It does not route it and does not
 * settle it. Thus Service Bus gives it again only when its lock expires (60 s in the load test).
 * Newer messages then passed it (T-213). The bridge gives such a message back (abandon) before the
 * client closes. This also applies with sessions. See docs/testing/test-catalog.md (T-218).
 */
class ServiceBusStopReleaseIT {

    private static final String QUEUE = "sb.stop";
    private static final String SESSION_QUEUE = "sb.stop.session";

    @Test
    void aMessageReceivedDuringTheStopIsGivenBackAtOnce() throws Exception {
        stopWhileAMessageIsInWork(QUEUE, "");
    }

    @Test
    void withSessionsAMessageReceivedDuringTheStopIsGivenBackAtOnce() throws Exception {
        stopWhileAMessageIsInWork(SESSION_QUEUE, "&sessionEnabled=true&maxConcurrentSessions=1");
    }

    private void stopWhileAMessageIsInWork(String queue, String options) throws Exception {
        List<String> routed = new CopyOnWriteArrayList<>();
        CountDownLatch firstInWork = new CountDownLatch(1);
        try (CamelContext camel = new DefaultCamelContext()) {
            camel.addComponent("azure-servicebus", new ReleasingServiceBusComponent());
            camel.getShutdownStrategy().setTimeout(30);
            camel.addRoutes(new RouteBuilder() {
                @Override
                public void configure() {
                    from("azure-servicebus:" + queue + "?serviceBusType=queue&serviceBusReceiveMode=PEEK_LOCK"
                            + "&maxConcurrentCalls=1&prefetchCount=0&maxAutoLockRenewDuration=300000"
                            + options + "&connectionString=RAW(" + ServiceBusInfrastructure.connectionString() + ")")
                            .routeId("stop")
                            .process(exchange -> {
                                String body = exchange.getMessage().getBody(String.class);
                                routed.add(body);
                                if (body.equals("first")) {
                                    firstInWork.countDown();
                                    // The stop starts while this message is in work.
                                    Thread.sleep(4_000);
                                }
                            });
                }
            });
            camel.start();
            send(queue, "first", "second");
            assertThat(firstInWork.await(30, TimeUnit.SECONDS)).isTrue();

            camel.getRouteController().stopRoute("stop");
            long stopped = System.nanoTime();

            try (ServiceBusReceiverClient receiver = receiver(queue)) {
                ServiceBusReceivedMessage again = null;
                for (ServiceBusReceivedMessage message : receiver.receiveMessages(1, Duration.ofSeconds(30))) {
                    again = message;
                    receiver.complete(message);
                }
                long waited = Duration.ofNanos(System.nanoTime() - stopped).toMillis();
                assertThat(routed).as("messages routed").containsExactly("first");
                assertThat(again).as("message available again within 30 s after the stop").isNotNull();
                assertThat(again.getBody().toString()).isEqualTo("second");
                // The lock of the queue is 60 s. When the bridge gives the message back, it is there immediately.
                assertThat(waited).as("milliseconds from the stop until the message was received again")
                        .isLessThan(10_000);
                // The first message was completed and does not come again.
                assertThat(receiver.receiveMessages(1, Duration.ofSeconds(3))).isEmpty();
            }
        }
    }

    private static ServiceBusClientBuilder client() {
        return new ServiceBusClientBuilder().connectionString(ServiceBusInfrastructure.connectionString());
    }

    private static void send(String queue, String... bodies) {
        try (ServiceBusSenderClient sender = client().sender().queueName(queue).buildClient()) {
            for (String body : bodies) {
                ServiceBusMessage message = new ServiceBusMessage(body);
                if (queue.equals(SESSION_QUEUE)) {
                    message.setSessionId("s1");
                }
                sender.sendMessage(message);
            }
        }
    }

    private static ServiceBusReceiverClient receiver(String queue) {
        if (queue.equals(SESSION_QUEUE)) {
            return client().sessionReceiver().queueName(queue).buildClient().acceptSession("s1");
        }
        return client().receiver().queueName(queue).buildClient();
    }
}
