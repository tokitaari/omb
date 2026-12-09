package io.github.tokitaari.omb.config;

/**
 * A source, target or dead-letter endpoint of a bridge route.
 *
 * <p>IBM MQ endpoints need a {@code queue}. RabbitMQ endpoints need a {@code queue} (published via
 * the default exchange, consumed directly) or, as a target only, an {@code exchange} with a
 * {@code routing-key}.
 *
 * @param type       endpoint kind
 * @param queue      queue name
 * @param exchange   RabbitMQ exchange for publishing; empty or absent means the default exchange
 * @param routingKey RabbitMQ routing key for publishing
 */
public record EndpointDefinition(EndpointType type, String queue, String exchange, String routingKey) {

    public EndpointDefinition {
        if (type == null) {
            throw new IllegalArgumentException("endpoint type is required (ibmmq or rabbitmq)");
        }
        switch (type) {
            case IBMMQ -> {
                if (isBlank(queue)) {
                    throw new IllegalArgumentException("ibmmq endpoint requires a queue");
                }
            }
            case RABBITMQ -> {
                if (isBlank(queue) && isBlank(routingKey)) {
                    throw new IllegalArgumentException("rabbitmq endpoint requires a queue or routing-key");
                }
            }
        }
        exchange = exchange == null ? "" : exchange;
    }

    /** Routing key used when publishing to RabbitMQ: the explicit key, otherwise the queue name. */
    public String publishRoutingKey() {
        return isBlank(routingKey) ? queue : routingKey;
    }

    static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
