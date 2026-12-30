package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.EndpointType;
import org.junit.jupiter.api.Test;

/** The texts that the message history gets from a route. See docs/testing/test-catalog.md (T-364, T-368). */
class RouteHistoryTest {

    private static EndpointDefinition rabbit(String queue, String exchange, String routingKey, String connection) {
        return new EndpointDefinition(EndpointType.RABBITMQ, queue, exchange, routingKey, null, connection, null, null,
                null, null, null);
    }

    // T-368 A RabbitMQ target shows its exchange and routing key, and a named connection
    @Test
    void describesTheTarget() {
        assertThat(RouteHistory.describeTarget(rabbit("orders", null, null, null))).isEqualTo("rabbitmq:orders");
        assertThat(RouteHistory.describeTarget(rabbit(null, "orders", "new", null))).isEqualTo("rabbitmq:orders/new");
        assertThat(RouteHistory.describeTarget(rabbit(null, "orders", "new", "partner")))
                .isEqualTo("rabbitmq:partner:orders/new");
    }

    // T-364 The error type has the classes of the failure, but never its text
    @Test
    void theErrorTypeHasNoText() {
        Exception root = new NumberFormatException("For input string: \"SECRET\"");
        assertThat(RouteHistory.errorType(null)).isNull();
        assertThat(RouteHistory.errorType(root)).isEqualTo("NumberFormatException");
        assertThat(RouteHistory.errorType(new IllegalStateException("SECRET", new RuntimeException(root))))
                .isEqualTo("IllegalStateException (NumberFormatException)");
    }
}
