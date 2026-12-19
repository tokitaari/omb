package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.stream.IntStream;

import com.rabbitmq.client.Channel;
import com.rabbitmq.client.Connection;
import com.rabbitmq.client.ConnectionFactory;
import com.rabbitmq.client.DefaultConsumer;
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
 * A consumer that the broker still thinks is alive holds a message. This is the state after a
 * broken link: the bridge reconnects, but the broker keeps the consumer of the old connection until
 * the heartbeat timeout. The bridge must not take newer messages while that message is held, so it
 * consumes as an exclusive consumer. When the stale consumer is gone, the held message comes first.
 * See docs/testing/test-catalog.md (T-243).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=stale-consumer",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.stale.in",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.stale.out"
})
@DirtiesContext
class RabbitMqStaleConsumerIT {

    private static BrokerClient brokers;
    private static Connection staleConnection;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() throws Exception {
        // Runs before the Spring context starts, so the stale consumer is on the queue before the route.
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.stale.in");
        brokers.declareRabbitQueue("omb.stale.out");
        brokers.publishToRabbit("omb.stale.in", "message-0");

        ConnectionFactory factory = new ConnectionFactory();
        factory.setHost(TestInfrastructure.RABBITMQ.getHost());
        factory.setPort(TestInfrastructure.RABBITMQ.getAmqpPort());
        factory.setUsername(TestInfrastructure.RABBITMQ.getAdminUsername());
        factory.setPassword(TestInfrastructure.RABBITMQ.getAdminPassword());
        staleConnection = factory.newConnection("stale-consumer");
        Channel channel = staleConnection.createChannel();
        channel.basicQos(1);
        // Takes message-0 and never acknowledges it, like the consumer of a dead connection.
        channel.basicConsume("omb.stale.in", false, new DefaultConsumer(channel));
        long deadline = System.currentTimeMillis() + 10_000;
        while (channel.messageCount("omb.stale.in") > 0 && System.currentTimeMillis() < deadline) {
            Thread.sleep(100);
        }
    }

    @AfterAll
    static void cleanUp() throws Exception {
        if (staleConnection != null && staleConnection.isOpen()) {
            staleConnection.close();
        }
        brokers.deleteRabbitQueue("omb.stale.in");
        brokers.deleteRabbitQueue("omb.stale.out");
        brokers.close();
    }

    @Test
    void waitsForTheStaleConsumerAndKeepsTheOrder() throws Exception {
        List<String> later = IntStream.range(1, 10).mapToObj(i -> "message-" + i).toList();
        later.forEach(body -> brokers.publishToRabbit("omb.stale.in", body));

        // While the stale consumer holds message-0, the bridge takes nothing.
        assertThat(brokers.receiveFromRabbit("omb.stale.out", 1, 8_000)).isEmpty();

        // The broker removes the stale consumer (heartbeat timeout) and returns message-0 to the queue.
        staleConnection.close();

        List<String> expected = IntStream.range(0, 10).mapToObj(i -> "message-" + i).toList();
        assertThat(brokers.receiveFromRabbit("omb.stale.out", 10, 60_000))
                .as("message-0 first, then the others in order")
                .containsExactlyElementsOf(expected);
    }
}
