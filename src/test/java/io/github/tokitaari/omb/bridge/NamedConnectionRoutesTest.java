package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.EndpointType;
import io.github.tokitaari.omb.config.IbmMqConnection;
import io.github.tokitaari.omb.config.IbmMqConnections;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.config.RabbitMqConnection;
import io.github.tokitaari.omb.config.RabbitMqConnections;
import org.apache.camel.component.jms.JmsComponent;
import org.apache.camel.component.springrabbit.SpringRabbitMQComponent;
import org.apache.camel.impl.DefaultCamelContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Endpoints on a named connection use their own Camel component, so the default connection does
 * not change. Changed settings get a new component. The bridge closes connections that it does not
 * use. Nothing connects here: factories connect only when a route starts.
 * See docs/testing/test-catalog.md (T-84).
 */
class NamedConnectionRoutesTest {

    private static final RabbitMqConnection PARTNER = new RabbitMqConnection("rmq", null, null, "omb", "secret");
    private static final IbmMqConnection CENTRAL = new IbmMqConnection("QM2", "DEV.APP.SVRCONN", "mq2(1414)", "app", "secret");

    private final DefaultCamelContext camel = new DefaultCamelContext();
    private final MessagingConnections connections = new MessagingConnections(camel, null, null, null,
            Duration.ofSeconds(10));

    @AfterEach
    void close() throws Exception {
        connections.close();
        camel.close();
    }

    private static OmbProperties config(RabbitMqConnection partner, IbmMqConnection central) {
        return new OmbProperties(List.of(), Map.of(), Map.of(), new RabbitMqConnections(Map.of("partner", partner)),
                new IbmMqConnections(Map.of("central", central)));
    }

    private static EndpointDefinition endpoint(EndpointType type, String connection) {
        return new EndpointDefinition(type, "Q", null, null, null, connection, null, null, null);
    }

    private OmbProperties withRoute(OmbProperties config, EndpointDefinition source, EndpointDefinition target) {
        return config.withRoutes(List.of(new io.github.tokitaari.omb.config.BridgeRouteDefinition("r", source, target,
                null, null, null, null)));
    }

    @Test
    void endpointsWithoutConnectionKeepTheDefaultComponents() {
        BridgeRoutes routes = new BridgeRoutes(config(PARTNER, CENTRAL), connections, null, null, null, null, null, null);
        assertThat(routes.sourceUri(endpoint(EndpointType.IBMMQ, null)))
                .isEqualTo("ibmmq:queue:Q?concurrentConsumers=1&maxConcurrentConsumers=1");
        assertThat(routes.sourceUri(endpoint(EndpointType.RABBITMQ, "default")))
                .startsWith("spring-rabbitmq:default?queues=Q&");
        assertThat(connections.open()).isEmpty();
    }

    @Test
    void namedConnectionsGetTheirOwnComponentConfiguredLikeTheDefault() {
        BridgeRoutes routes = new BridgeRoutes(config(PARTNER, CENTRAL), connections, null, null, null, null, null, null);
        assertThat(routes.sourceUri(endpoint(EndpointType.IBMMQ, "central")))
                .isEqualTo("ibmmq-central-1:queue:Q?concurrentConsumers=1&maxConcurrentConsumers=1");
        assertThat(routes.sourceUri(endpoint(EndpointType.RABBITMQ, "partner")))
                .startsWith("spring-rabbitmq-partner-2:default?queues=Q&").contains("prefetchCount=1");
        // The same connection is shared by all routes that use it.
        assertThat(routes.sourceUri(endpoint(EndpointType.IBMMQ, "central"))).startsWith("ibmmq-central-1:");

        JmsComponent jms = camel.getComponent("ibmmq-central-1", JmsComponent.class);
        assertThat(jms.getConfiguration().isTransacted()).isTrue();
        assertThat(jms.getConfiguration().getConnectionFactory())
                .isInstanceOf(org.springframework.jms.connection.CachingConnectionFactory.class);
        SpringRabbitMQComponent rabbit = camel.getComponent("spring-rabbitmq-partner-2", SpringRabbitMQComponent.class);
        var factory = (org.springframework.amqp.rabbit.connection.CachingConnectionFactory) rabbit.getConnectionFactory();
        assertThat(factory.getHost()).isEqualTo("rmq");
        assertThat(factory.getPort()).isEqualTo(5672);
        assertThat(factory.getVirtualHost()).isEqualTo("/");
        assertThat(factory.isPublisherConfirms()).isTrue();
        assertThat(factory.isPublisherReturns()).isTrue();
        assertThat(connections.open()).containsOnlyKeys("rabbitmq:partner", "ibmmq:central");
    }

    @Test
    void changedSettingsGetANewComponentAndUnusedConnectionsAreClosed() {
        OmbProperties before = withRoute(config(PARTNER, CENTRAL), endpoint(EndpointType.IBMMQ, "central"),
                endpoint(EndpointType.RABBITMQ, "partner"));
        BridgeRoutes old = new BridgeRoutes(before, connections, null, null, null, null, null, null);
        assertThat(old.sourceUri(endpoint(EndpointType.IBMMQ, "central"))).startsWith("ibmmq-central-1:");
        connections.rabbit(endpoint(EndpointType.RABBITMQ, "partner"), before);

        IbmMqConnection moved = new IbmMqConnection("QM3", "DEV.APP.SVRCONN", "mq3(1414)", "app", "secret");
        OmbProperties after = withRoute(config(PARTNER, moved), endpoint(EndpointType.IBMMQ, "central"),
                endpoint(EndpointType.RABBITMQ, "partner"));
        BridgeRoutes changed = new BridgeRoutes(after, connections, null, null, null, null, null, null);
        assertThat(changed.sourceUri(endpoint(EndpointType.IBMMQ, "central"))).startsWith("ibmmq-central-3:");
        // The old component is still there for routes that have not been stopped yet.
        assertThat(camel.hasComponent("ibmmq-central-1")).isNotNull();

        connections.retain(after);
        assertThat(camel.hasComponent("ibmmq-central-1")).isNull();
        assertThat(camel.hasComponent("ibmmq-central-3")).isNotNull();
        assertThat(camel.hasComponent("spring-rabbitmq-partner-2")).isNotNull();

        connections.retain(after.withRoutes(List.of()));
        assertThat(connections.open()).isEmpty();
        assertThat(camel.hasComponent("ibmmq-central-3")).isNull();
        assertThat(camel.hasComponent("spring-rabbitmq-partner-2")).isNull();
    }
}
