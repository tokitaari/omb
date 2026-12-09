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
 * @param routingKey    RabbitMQ routing key for publishing
 * @param messageFormat IBM MQ only: how messages are written; defaults to {@link MessageFormat#MQSTR}
 */
public record EndpointDefinition(
        EndpointType type, String queue, String exchange, String routingKey, MessageFormat messageFormat) {

    public EndpointDefinition {
        if (type == null) {
            throw new IllegalArgumentException("endpoint type is required (ibmmq or rabbitmq)");
        }
        switch (type) {
            case IBMMQ -> {
                if (isBlank(queue)) {
                    throw new IllegalArgumentException("ibmmq endpoint requires a queue");
                }
                messageFormat = messageFormat == null ? MessageFormat.MQSTR : messageFormat;
            }
            case RABBITMQ -> {
                if (isBlank(queue) && isBlank(routingKey)) {
                    throw new IllegalArgumentException("rabbitmq endpoint requires a queue or routing-key");
                }
                if (messageFormat != null) {
                    throw new IllegalArgumentException("message-format applies only to ibmmq endpoints");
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
