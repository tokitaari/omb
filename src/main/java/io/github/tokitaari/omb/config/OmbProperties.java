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
 */
@ConfigurationProperties(prefix = "omb")
public record OmbProperties(List<BridgeRouteDefinition> routes, Map<String, SmbConnection> smb,
        Map<String, ServiceBusConnection> servicebus) {

    /** A configuration without Service Bus connections. */
    public OmbProperties(List<BridgeRouteDefinition> routes, Map<String, SmbConnection> smb) {
        this(routes, smb, null);
    }

    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public OmbProperties {
        routes = routes == null ? List.of() : List.copyOf(routes);
        smb = smb == null ? Map.of() : Map.copyOf(smb);
        servicebus = servicebus == null ? Map.of() : Map.copyOf(servicebus);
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
                if (endpoint.type() == EndpointType.SERVICEBUS && !servicebus.containsKey(endpoint.connection())) {
                    throw new IllegalArgumentException("route '" + route.id() + "' references unknown servicebus connection '"
                            + endpoint.connection() + "' (define it under omb.servicebus." + endpoint.connection() + ")");
                }
            }
        }
    }
}
