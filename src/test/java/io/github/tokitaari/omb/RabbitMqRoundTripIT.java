package io.github.tokitaari.omb;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import io.github.tokitaari.omb.support.TestInfrastructure;
import org.apache.camel.ConsumerTemplate;
import org.apache.camel.ProducerTemplate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.AmqpAdmin;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Makes sure that the bridge can publish to RabbitMQ and consume from it with Camel {@code spring-rabbitmq}.
 *
 * <p>Setup: RabbitMQ 4.4.1 container (Testcontainers). The test declares the durable queue
 * {@code omb.smoke} before each test. Expected: the message published to the default exchange
 * arrives from the queue with no change within 10 seconds. See docs/testing/test-catalog.md (T-02).
 */
@SpringBootTest
class RabbitMqRoundTripIT {

    private static final String QUEUE = "omb.smoke";

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @Autowired
    ProducerTemplate producer;

    @Autowired
    ConsumerTemplate consumer;

    @Autowired
    AmqpAdmin amqpAdmin;

    @BeforeEach
    void declareQueue() {
        // Broker topology is owned by the operator; the bridge does not create queues implicitly.
        amqpAdmin.declareQueue(QueueBuilder.durable(QUEUE).build());
    }

    @Test
    void messageSentToRabbitMqCanBeReceivedAgain() {
        // Default exchange: the routing key is the queue name.
        String endpoint = "spring-rabbitmq:default?queues=" + QUEUE + "&routingKey=" + QUEUE;
        String payload = "hello rabbit " + UUID.randomUUID();

        producer.sendBody(endpoint, payload);

        assertThat(consumer.receiveBody(endpoint, 10_000, String.class)).isEqualTo(payload);
    }
}
