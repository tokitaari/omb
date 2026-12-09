package io.github.tokitaari.omb.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;

/**
 * Route definitions must be rejected at startup when they are incomplete, so that a misconfigured
 * bridge never starts and silently drops messages. See docs/testing/test-catalog.md (T-05).
 */
class BridgeRouteValidationTest {

    private static final EndpointDefinition MQ = new EndpointDefinition(EndpointType.IBMMQ, "DEV.QUEUE.1", null, null, null);
    private static final EndpointDefinition RABBIT = new EndpointDefinition(EndpointType.RABBITMQ, null, "", "omb.in", null);

    @Test
    void completeRouteIsAcceptedWithDefaults() {
        BridgeRouteDefinition route = new BridgeRouteDefinition("r1", MQ, RABBIT, null, null, null, null);

        assertThat(route.redelivery().maxRedeliveries()).isEqualTo(-1);
        assertThat(route.redelivery().initialDelay()).isEqualTo(Duration.ofSeconds(1));
        assertThat(route.redelivery().maxDelay()).isEqualTo(Duration.ofMinutes(1));
        assertThat(route.deadLetter()).isNull();
    }

    @Test
    void routeWithoutIdIsRejected() {
        assertThatThrownBy(() -> new BridgeRouteDefinition(" ", MQ, RABBIT, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("id");
    }

    @Test
    void routeWithoutSourceOrTargetIsRejected() {
        assertThatThrownBy(() -> new BridgeRouteDefinition("r1", null, RABBIT, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("r1").hasMessageContaining("source");
        assertThatThrownBy(() -> new BridgeRouteDefinition("r1", MQ, null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("r1").hasMessageContaining("target");
    }

    @Test
    void ibmMqEndpointNeedsQueue() {
        assertThatThrownBy(() -> new EndpointDefinition(EndpointType.IBMMQ, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("queue");
    }

    @Test
    void rabbitMqEndpointNeedsQueueOrRoutingKey() {
        assertThatThrownBy(() -> new EndpointDefinition(EndpointType.RABBITMQ, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("queue or routing-key");
    }

    @Test
    void ibmMqEndpointWritesPlainMqstrByDefault() {
        assertThat(MQ.messageFormat()).isEqualTo(MessageFormat.MQSTR);
        assertThat(new EndpointDefinition(EndpointType.IBMMQ, "Q", null, null, MessageFormat.JMS).messageFormat())
                .isEqualTo(MessageFormat.JMS);
    }

    @Test
    void messageFormatOnRabbitMqEndpointIsRejected() {
        assertThatThrownBy(() -> new EndpointDefinition(EndpointType.RABBITMQ, "q", null, null, MessageFormat.JMS))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("message-format");
    }

    @Test
    void finiteRedeliveryWithoutDeadLetterIsRejected() {
        // Otherwise messages would be dropped after the last attempt.
        RedeliveryPolicy finite = new RedeliveryPolicy(3, null, null);
        assertThatThrownBy(() -> new BridgeRouteDefinition("r1", MQ, RABBIT, null, null, finite, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("dead-letter");
    }

    @Test
    void duplicateRouteIdsAreRejected() {
        BridgeRouteDefinition route = new BridgeRouteDefinition("r1", MQ, RABBIT, null, null, null, null);
        assertThatThrownBy(() -> new OmbProperties(List.of(route, route)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("r1");
    }
}
