package io.github.tokitaari.omb.history;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import com.azure.messaging.servicebus.ServiceBusClientBuilder;
import com.azure.messaging.servicebus.ServiceBusMessage;
import com.azure.messaging.servicebus.ServiceBusReceiverClient;
import com.azure.messaging.servicebus.ServiceBusSenderClient;
import com.azure.messaging.servicebus.models.ServiceBusReceiveMode;
import io.github.tokitaari.omb.support.ServiceBusInfrastructure;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The message history with Azure Service Bus as source and as target, with a correlation id.
 * See docs/testing/test-catalog.md (T-362).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=hist-sb",
        "omb.routes[0].source.type=servicebus",
        "omb.routes[0].source.connection=test",
        "omb.routes[0].source.queue=sb.in",
        "omb.routes[0].target.type=servicebus",
        "omb.routes[0].target.connection=test",
        "omb.routes[0].target.queue=sb.out"
})
@DirtiesContext
class MessageHistoryServiceBusIT {

    @Autowired
    JdbcTemplate jdbc;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
        ServiceBusInfrastructure.register(registry);
    }

    @Test
    void serviceBusAsSourceAndAsTarget() {
        ServiceBusClientBuilder serviceBus = new ServiceBusClientBuilder()
                .connectionString(ServiceBusInfrastructure.connectionString());
        try (ServiceBusSenderClient sender = serviceBus.sender().queueName("sb.in").buildClient()) {
            sender.sendMessage(new ServiceBusMessage("hello").setMessageId("hist-sb-1").setCorrelationId("case-4711"));
        }

        await().atMost(Duration.ofSeconds(30)).untilAsserted(() -> assertThat(events()).hasSize(2));

        List<Map<String, Object>> events = events();
        assertThat(events).allSatisfy(e -> assertThat(e).containsEntry("message_id", "hist-sb-1")
                .containsEntry("correlation_id", "case-4711").containsEntry("source", "servicebus:test:sb.in")
                .containsEntry("size_bytes", 5L));
        assertThat(events.get(0)).containsEntry("event", "received");
        assertThat(events.get(1)).containsEntry("event", "delivered").containsEntry("target", "servicebus:test:sb.out")
                .containsEntry("target_message_id", "hist-sb-1");
        try (ServiceBusReceiverClient receiver = serviceBus.receiver().queueName("sb.out")
                .receiveMode(ServiceBusReceiveMode.RECEIVE_AND_DELETE).buildClient()) {
            assertThat(receiver.receiveMessages(1, Duration.ofSeconds(10)))
                    .extracting(m -> m.getMessageId()).containsExactly("hist-sb-1");
        }
    }

    private List<Map<String, Object>> events() {
        return jdbc.queryForList("SELECT * FROM OMB_MESSAGE_EVENT WHERE route_id = 'hist-sb' ORDER BY id");
    }
}
