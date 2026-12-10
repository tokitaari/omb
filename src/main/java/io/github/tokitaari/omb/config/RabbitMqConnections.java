package io.github.tokitaari.omb.config;

import java.util.Map;

/**
 * The named RabbitMQ connections under {@code omb.rabbitmq}. The other settings there (such as
 * {@code confirm-timeout}) belong to the deployment and are not part of the route configuration.
 *
 * @param connections RabbitMQ brokers by name
 */
public record RabbitMqConnections(Map<String, RabbitMqConnection> connections) {

    public RabbitMqConnections {
        connections = connections == null ? Map.of() : Map.copyOf(connections);
        NamedConnections.checkNames("omb.rabbitmq.connections", connections.keySet(), "spring.rabbitmq.*");
    }

    public static final RabbitMqConnections NONE = new RabbitMqConnections(Map.of());
}
