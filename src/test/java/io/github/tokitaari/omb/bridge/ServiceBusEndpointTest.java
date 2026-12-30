package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import com.azure.messaging.servicebus.ServiceBusMessage;
import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.EndpointType;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.config.ServiceBusConnection;
import org.apache.camel.Exchange;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.support.DefaultExchange;
import org.junit.jupiter.api.Test;

/**
 * How Service Bus sources are consumed and how messages are written to Service Bus. See
 * docs/testing/test-catalog.md (T-76).
 */
class ServiceBusEndpointTest {

    private final BridgeRoutes routes = new BridgeRoutes(new OmbProperties(List.of(), Map.of(), Map.of(
            "sas", new ServiceBusConnection("Endpoint=sb://x.servicebus.windows.net/;SharedAccessKeyName=k;SharedAccessKey=s", null),
            "entra", new ServiceBusConnection(null, "contoso.servicebus.windows.net"))),
            null, null, null, null, null, null, null);

    private static EndpointDefinition endpoint(String connection, String queue, String topic, String subscription,
            Boolean sessions) {
        return new EndpointDefinition(EndpointType.SERVICEBUS, queue, null, null, null, connection, null, null, null,
                null, null, topic, subscription, sessions);
    }

    @Test
    void queueSourceUsesPeekLockOneMessageAtATimeAndTheConnectionString() {
        assertThat(routes.sourceUri(endpoint("sas", "orders", null, null, null)))
                .startsWith("azure-servicebus:orders?serviceBusType=queue&")
                .contains("serviceBusReceiveMode=PEEK_LOCK", "maxConcurrentCalls=1", "prefetchCount=0",
                        "maxAutoLockRenewDuration=604800000",
                        "connectionString=RAW(Endpoint=sb://x.servicebus.windows.net/;SharedAccessKeyName=k;SharedAccessKey=s)")
                .doesNotContain("sessionEnabled", "credentialType");
    }

    @Test
    void topicSourceWithSessionsSignsInWithEntraId() {
        assertThat(routes.sourceUri(endpoint("entra", null, "events", "omb", true)))
                .startsWith("azure-servicebus:events?serviceBusType=topic&subscriptionName=omb&")
                .contains("sessionEnabled=true", "maxConcurrentSessions=8", "maxConcurrentCalls=1",
                        "credentialType=AZURE_IDENTITY", "fullyQualifiedNamespace=contoso.servicebus.windows.net")
                .doesNotContain("connectionString");
    }

    @Test
    void messagesCarryTheSourceIdAsMessageIdAndAreTyped() {
        Exchange exchange = new DefaultExchange(new DefaultCamelContext());
        exchange.getMessage().setBody("hello");
        exchange.getMessage().setHeader("JMSMessageID", "ID:414d51");
        exchange.getMessage().setHeader("ombDeadLetterReason", "boom");
        exchange.getMessage().setHeader("unrelated", "x");

        ServiceBusMessage message = ServiceBusSender.toServiceBusMessage(exchange,
                endpoint("sas", "orders", null, null, null), "ID:414d51", "r1");

        assertThat(message.getMessageId()).isEqualTo("ID:414d51");
        assertThat(message.getBody().toString()).isEqualTo("hello");
        assertThat(message.getContentType()).isEqualTo("text/plain");
        assertThat(message.getSessionId()).isNull();
        assertThat(message.getApplicationProperties())
                .containsEntry(ServiceBusSender.SOURCE_MESSAGE_ID, "ID:414d51")
                .containsEntry("ombDeadLetterReason", "boom")
                .doesNotContainKey("unrelated");
    }

    @Test
    void sessionTargetsKeepTheIncomingSessionOrUseTheRouteId() {
        Exchange exchange = new DefaultExchange(new DefaultCamelContext());
        exchange.getMessage().setBody(new byte[] {1, 2});
        EndpointDefinition target = endpoint("sas", null, "events", null, true);

        ServiceBusMessage withoutSession = ServiceBusSender.toServiceBusMessage(exchange, target, "id-1", "r1");
        exchange.getMessage().setHeader("CamelAzureServiceBusSessionId", "customer-7");
        ServiceBusMessage withSession = ServiceBusSender.toServiceBusMessage(exchange, target, "id-1", "r1");

        assertThat(withoutSession.getSessionId()).isEqualTo("r1");
        assertThat(withoutSession.getContentType()).isEqualTo("application/octet-stream");
        assertThat(withSession.getSessionId()).isEqualTo("customer-7");
    }
}
