package io.github.tokitaari.omb.config;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Bridge configuration bound from {@code omb.*}.
 *
 * @param routes the bridge routes to run
 */
@ConfigurationProperties(prefix = "omb")
public record OmbProperties(List<BridgeRouteDefinition> routes) {

    public OmbProperties {
        routes = routes == null ? List.of() : List.copyOf(routes);
        Set<String> ids = new HashSet<>();
        for (BridgeRouteDefinition route : routes) {
            if (!ids.add(route.id())) {
                throw new IllegalArgumentException("duplicate route id '" + route.id() + "'");
            }
        }
    }
}
