package io.github.tokitaari.omb.config;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Bridge configuration bound from {@code omb.*}.
 *
 * @param routes the bridge routes to run
 * @param smb        named SMB connections referenced by SMB endpoints
 * @param servicebus named Azure Service Bus connections referenced by Service Bus endpoints
 * @param rabbitmq   named RabbitMQ connections ({@code omb.rabbitmq.connections}) referenced by RabbitMQ endpoints
 * @param ibmmq      named IBM MQ connections ({@code omb.ibmmq.connections}) referenced by IBM MQ endpoints
 * @param sftp       named SFTP connections referenced by SFTP endpoints
 */
@ConfigurationProperties(prefix = "omb")
public record OmbProperties(List<BridgeRouteDefinition> routes, Map<String, SmbConnection> smb,
        Map<String, ServiceBusConnection> servicebus, RabbitMqConnections rabbitmq, IbmMqConnections ibmmq,
        Map<String, SftpConnection> sftp) {

    /** A configuration without Service Bus, named RabbitMQ and named IBM MQ connections. */
    public OmbProperties(List<BridgeRouteDefinition> routes, Map<String, SmbConnection> smb) {
        this(routes, smb, null);
    }

    /** A configuration without named RabbitMQ and IBM MQ connections. */
    public OmbProperties(List<BridgeRouteDefinition> routes, Map<String, SmbConnection> smb,
            Map<String, ServiceBusConnection> servicebus) {
        this(routes, smb, servicebus, null, null);
    }

    /** A configuration without SFTP connections. */
    public OmbProperties(List<BridgeRouteDefinition> routes, Map<String, SmbConnection> smb,
            Map<String, ServiceBusConnection> servicebus, RabbitMqConnections rabbitmq, IbmMqConnections ibmmq) {
        this(routes, smb, servicebus, rabbitmq, ibmmq, null);
    }

    /** The same connections with other routes. */
    public OmbProperties withRoutes(List<BridgeRouteDefinition> otherRoutes) {
        return new OmbProperties(otherRoutes, smb, servicebus, rabbitmq, ibmmq, sftp);
    }

    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public OmbProperties {
        routes = routes == null ? List.of() : List.copyOf(routes);
        smb = smb == null ? Map.of() : Map.copyOf(smb);
        servicebus = servicebus == null ? Map.of() : Map.copyOf(servicebus);
        sftp = sftp == null ? Map.of() : Map.copyOf(sftp);
        rabbitmq = rabbitmq == null ? RabbitMqConnections.NONE : rabbitmq;
        ibmmq = ibmmq == null ? IbmMqConnections.NONE : ibmmq;
        Set<String> ids = new HashSet<>();
        for (BridgeRouteDefinition route : routes) {
            if (!ids.add(route.id())) {
                throw new IllegalArgumentException("duplicate route id '" + route.id() + "'");
            }
            for (EndpointDefinition endpoint : Stream.of(route.source(), route.target(), route.deadLetter())
                    .filter(Objects::nonNull).toList()) {
                if (endpoint.type() == EndpointType.SMB && !smb.containsKey(endpoint.connection())) {
                    throw new IllegalArgumentException("route '" + route.id() + "' references unknown smb connection '"
                            + endpoint.connection() + "' (define it under omb.smb." + endpoint.connection() + ")");
                }
                if (endpoint.type() == EndpointType.SFTP && !sftp.containsKey(endpoint.connection())) {
                    throw new IllegalArgumentException("route '" + route.id() + "' references unknown sftp connection '"
                            + endpoint.connection() + "' (define it under omb.sftp." + endpoint.connection() + ")");
                }
                if (endpoint.type() == EndpointType.SERVICEBUS && !servicebus.containsKey(endpoint.connection())) {
                    throw new IllegalArgumentException("route '" + route.id() + "' references unknown servicebus connection '"
                            + endpoint.connection() + "' (define it under omb.servicebus." + endpoint.connection() + ")");
                }
                String name = NamedConnections.nameOf(endpoint);
                boolean named = !NamedConnections.DEFAULT.equals(name);
                if (named && endpoint.type() == EndpointType.RABBITMQ && !rabbitmq.connections().containsKey(name)) {
                    throw new IllegalArgumentException("route '" + route.id() + "' references unknown rabbitmq connection '"
                            + name + "' (define it under omb.rabbitmq.connections." + name + ")");
                }
                if (named && endpoint.type() == EndpointType.IBMMQ && !ibmmq.connections().containsKey(name)) {
                    throw new IllegalArgumentException("route '" + route.id() + "' references unknown ibmmq connection '"
                            + name + "' (define it under omb.ibmmq.connections." + name + ")");
                }
            }
        }
        DeadLetterSharing.of(routes).checkDirectories();
    }
}
