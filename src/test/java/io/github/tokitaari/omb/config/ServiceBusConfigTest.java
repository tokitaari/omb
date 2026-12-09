package io.github.tokitaari.omb.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Validation of Azure Service Bus connections and endpoints. See docs/testing/test-catalog.md (T-75).
 */
class ServiceBusConfigTest {

    private static final EndpointDefinition MQ = new EndpointDefinition(EndpointType.IBMMQ, "Q", null, null, null,
            null, null, null, null);

    static EndpointDefinition servicebus(String queue, String topic, String subscription, Boolean sessions) {
        return new EndpointDefinition(EndpointType.SERVICEBUS, queue, null, null, null, "azure", null, null, null,
                null, null, topic, subscription, sessions);
    }

    @Test
    void connectionNeedsEitherAConnectionStringOrANamespace() {
        assertThat(new ServiceBusConnection("${SB}", null).usesEntraId()).isFalse();
        assertThat(new ServiceBusConnection(null, "contoso.servicebus.windows.net").usesEntraId()).isTrue();
        assertThatThrownBy(() -> new ServiceBusConnection(null, " "))
                .hasMessageContaining("either a connection-string (SAS) or a namespace (Entra ID)");
        assertThatThrownBy(() -> new ServiceBusConnection("${SB}", "contoso.servicebus.windows.net"))
                .hasMessageContaining("not both");
        assertThatThrownBy(() -> new ServiceBusConnection(null, "sb://contoso/"))
                .hasMessageContaining("host name");
    }

    @Test
    void connectionNeverPrintsTheConnectionString() {
        assertThat(new ServiceBusConnection("Endpoint=sb://x/;SharedAccessKey=secret", null).toString())
                .doesNotContain("secret");
    }

    @Test
    void endpointNeedsAConnectionAndEitherAQueueOrATopic() {
        assertThatThrownBy(() -> new EndpointDefinition(EndpointType.SERVICEBUS, "q", null, null, null, null, null,
                null, null, null, null, null, null, null))
                .hasMessage("servicebus endpoint requires a connection");
        assertThatThrownBy(() -> servicebus(null, null, null, null))
                .hasMessage("servicebus endpoint requires a queue or a topic");
        assertThatThrownBy(() -> servicebus("q", "t", null, null))
                .hasMessage("servicebus endpoint requires a queue or a topic, not both");
        assertThatThrownBy(() -> servicebus("q", null, "s", null))
                .hasMessage("subscription applies only to servicebus topics");
        assertThat(servicebus(null, "t", "s", true).sessions()).isTrue();
        assertThat(servicebus("q", null, null, null).sessions()).isFalse();
    }

    @Test
    void serviceBusSettingsAreRejectedOnOtherEndpointTypes() {
        assertThatThrownBy(() -> new EndpointDefinition(EndpointType.RABBITMQ, "q", null, null, null, null, null,
                null, null, null, null, "t", null, null))
                .hasMessage("topic, subscription and sessions apply only to servicebus endpoints");
        assertThatThrownBy(() -> new EndpointDefinition(EndpointType.IBMMQ, "q", null, null, null, null, null,
                null, null, null, null, null, null, true))
                .hasMessage("topic, subscription and sessions apply only to servicebus endpoints");
        assertThatThrownBy(() -> new EndpointDefinition(EndpointType.SERVICEBUS, "q", null, null, MessageFormat.JMS,
                "azure", null, null, null, null, null, null, null, null))
                .hasMessage("message-format applies only to ibmmq endpoints");
    }

    @Test
    void aTopicSourceNeedsASubscriptionAndOnlyTheSourceHasOne() {
        assertThatThrownBy(() -> new BridgeRouteDefinition("r", servicebus(null, "t", null, null), MQ, null, null, null, null))
                .hasMessage("route 'r': servicebus topic source requires a subscription");
        assertThatThrownBy(() -> new BridgeRouteDefinition("r", MQ, servicebus(null, "t", "s", null), null, null, null, null))
                .hasMessage("route 'r': subscription applies only to the source");
        assertThat(new BridgeRouteDefinition("r", MQ, servicebus(null, "t", null, null), null, null, null, null).target().topic())
                .isEqualTo("t");
    }

    @Test
    void aServiceBusDeadLetterEndpointIsAQueueWithoutSessions() {
        RedeliveryPolicy finite = new RedeliveryPolicy(3, null, null);
        assertThat(new BridgeRouteDefinition("r", MQ, MQ, null, null, finite, servicebus("dlq", null, null, null))
                .deadLetter().queue()).isEqualTo("dlq");
        assertThatThrownBy(() -> new BridgeRouteDefinition("r", MQ, MQ, null, null, finite,
                servicebus(null, "t", null, null)))
                .hasMessage("route 'r': a servicebus dead-letter endpoint must be a queue without sessions,"
                        + " so dead letters can be listed, resent and deleted");
        assertThatThrownBy(() -> new BridgeRouteDefinition("r", MQ, MQ, null, null, finite,
                servicebus("dlq", null, null, true)))
                .hasMessage("route 'r': a servicebus dead-letter endpoint must be a queue without sessions,"
                        + " so dead letters can be listed, resent and deleted");
    }

    @Test
    void routesMustReferenceADefinedConnection() {
        BridgeRouteDefinition route = new BridgeRouteDefinition("r", servicebus("q", null, null, null), MQ, null, null, null, null);
        assertThatThrownBy(() -> new OmbProperties(List.of(route), Map.of(), Map.of()))
                .hasMessage("route 'r' references unknown servicebus connection 'azure' (define it under omb.servicebus.azure)");
        assertThat(new OmbProperties(List.of(route), Map.of(),
                Map.of("azure", new ServiceBusConnection("${SB}", null))).servicebus()).containsKey("azure");
    }
}
