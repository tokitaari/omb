package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import io.github.tokitaari.omb.config.DefaultConnections;
import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.EndpointType;
import io.github.tokitaari.omb.config.IbmMqConnections;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.config.RabbitMqConnection;
import io.github.tokitaari.omb.config.RabbitMqConnections;
import org.apache.camel.impl.DefaultCamelContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;

/**
 * RabbitMQ sources use an exclusive consumer, and RabbitMQ connections ask for a short heartbeat.
 * Together they keep the order after a broken link. The broker removes the consumer of the dead
 * connection soon. Until then, it refuses the new consumer.
 * See docs/testing/test-catalog.md (T-241, T-242).
 */
class RabbitMqConsumerSettingsTest {

    private static final RabbitMqConnection PARTNER = new RabbitMqConnection("rmq", null, null, "omb", "secret");

    private final DefaultCamelContext camel = new DefaultCamelContext();
    private MessagingConnections connections;

    @AfterEach
    void close() throws Exception {
        if (connections != null) {
            connections.close();
        }
        camel.close();
    }

    private static EndpointDefinition queue(String connection) {
        return new EndpointDefinition(EndpointType.RABBITMQ, "Q", null, null, null, connection, null, null, null);
    }

    private BridgeRoutes routes() {
        OmbProperties config = new OmbProperties(List.of(), Map.of(), Map.of(),
                new RabbitMqConnections(Map.of("partner", PARTNER)), IbmMqConnections.NONE);
        return new BridgeRoutes(config, connections, null, null, null, null, null, null);
    }

    @Test
    void rabbitSourcesUseAnExclusiveConsumer() {
        connections = new MessagingConnections(camel, null, null, null, Duration.ofSeconds(10));
        assertThat(routes().sourceUri(queue(null))).contains("exclusive=true").contains("prefetchCount=1");
        assertThat(routes().sourceUri(queue("partner"))).contains("exclusive=true").contains("prefetchCount=1");
    }

    @Test
    void namedConnectionsAskForTheDefaultHeartbeat() {
        CachingConnectionFactory factory = MessagingConnections.newRabbitFactory("partner", PARTNER);
        assertThat(MessagingConnections.DEFAULT_HEARTBEAT).isEqualTo(Duration.ofSeconds(15));
        assertThat(factory.getRabbitConnectionFactory().getRequestedHeartbeat()).isEqualTo(15);
        factory.destroy();
    }

    @Test
    void namedConnectionsAskForTheConfiguredHeartbeat() {
        connections = new MessagingConnections(camel, null, null, null, Duration.ofSeconds(10), null,
                DefaultConnections.ON, Duration.ofSeconds(7));
        MessagingConnections.Rabbit rabbit = connections.rabbit("partner", PARTNER);
        assertThat(((CachingConnectionFactory) rabbit.factory()).getRabbitConnectionFactory().getRequestedHeartbeat())
                .isEqualTo(7);
    }

    @Test
    void theDefaultConnectionAsksForTheDefaultHeartbeat() throws Exception {
        try (var in = getClass().getResourceAsStream("/application.yml")) {
            String text = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            assertThat(text).contains("requested-heartbeat: ${OMB_RABBITMQ_HEARTBEAT:15s}");
        }
    }
}
