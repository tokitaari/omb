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
 * @param smb    named SMB connections referenced by SMB endpoints
 */
@ConfigurationProperties(prefix = "omb")
public record OmbProperties(List<BridgeRouteDefinition> routes, Map<String, SmbConnection> smb) {

    public OmbProperties {
        routes = routes == null ? List.of() : List.copyOf(routes);
        smb = smb == null ? Map.of() : Map.copyOf(smb);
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
            }
        }
    }
}
