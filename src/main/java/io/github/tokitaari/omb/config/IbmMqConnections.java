package io.github.tokitaari.omb.config;

import java.util.Map;

/**
 * The named IBM MQ connections under {@code omb.ibmmq}. The other settings there (queue manager,
 * channel, ...) configure the default connection of the deployment and are not part of the route
 * configuration.
 *
 * @param connections IBM MQ queue managers by name
 */
public record IbmMqConnections(Map<String, IbmMqConnection> connections) {

    public IbmMqConnections {
        connections = connections == null ? Map.of() : Map.copyOf(connections);
        NamedConnections.checkNames("omb.ibmmq.connections", connections.keySet(), "omb.ibmmq.*");
    }

    public static final IbmMqConnections NONE = new IbmMqConnections(Map.of());
}
