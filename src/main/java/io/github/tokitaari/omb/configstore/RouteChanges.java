package io.github.tokitaari.omb.configstore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Stream;

import io.github.tokitaari.omb.config.BridgeRouteDefinition;
import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.EndpointType;
import io.github.tokitaari.omb.config.NamedConnections;
import io.github.tokitaari.omb.config.OmbProperties;

/**
 * The routes that differ between two configurations. A route also counts as changed when a named
 * connection it uses changed (SMB, SFTP, Service Bus, RabbitMQ or IBM MQ: address, credentials).
 */
public record RouteChanges(List<String> added, List<String> changed, List<String> removed) {

    /** The routes that are added, changed or removed from {@code before} to {@code after}. */
    public static RouteChanges between(OmbProperties before, OmbProperties after) {
        Map<String, BridgeRouteDefinition> old = byId(before);
        Map<String, BridgeRouteDefinition> now = byId(after);
        List<String> added = new ArrayList<>();
        List<String> changed = new ArrayList<>();
        List<String> removed = new ArrayList<>();
        now.forEach((id, route) -> {
            BridgeRouteDefinition previous = old.get(id);
            if (previous == null) {
                added.add(id);
            } else if (!previous.equals(route) || !connectionsOf(previous, before).equals(connectionsOf(route, after))) {
                changed.add(id);
            }
        });
        old.keySet().stream().filter(id -> !now.containsKey(id)).forEach(removed::add);
        return new RouteChanges(List.copyOf(added), List.copyOf(changed), List.copyOf(removed));
    }

    /** Whether no route changes. */
    public boolean isEmpty() {
        return added.isEmpty() && changed.isEmpty() && removed.isEmpty();
    }

    /** The routes to stop and remove: changed and removed ones. */
    public List<String> toStop() {
        return Stream.concat(changed.stream(), removed.stream()).toList();
    }

    /** The routes to build and start: added and changed ones. */
    public List<String> toStart() {
        return Stream.concat(added.stream(), changed.stream()).toList();
    }

    /** One line for each route, for example {@code changed: orders}. */
    public List<String> describe() {
        List<String> lines = new ArrayList<>();
        added.forEach(id -> lines.add("added: " + id));
        changed.forEach(id -> lines.add("changed: " + id));
        removed.forEach(id -> lines.add("removed: " + id));
        return lines;
    }

    private static Map<String, BridgeRouteDefinition> byId(OmbProperties config) {
        Map<String, BridgeRouteDefinition> routes = new LinkedHashMap<>();
        config.routes().forEach(route -> routes.put(route.id(), route));
        return routes;
    }

    private static List<Object> connectionsOf(BridgeRouteDefinition route, OmbProperties config) {
        return Stream.of(route.source(), route.target(), route.deadLetter())
                .filter(Objects::nonNull)
                .filter(endpoint -> endpoint.type() != EndpointType.IBMMQ && endpoint.type() != EndpointType.RABBITMQ
                        || !NamedConnections.usesDefault(endpoint))
                .map(endpoint -> (Object) List.of(endpoint.type(), endpoint.connection(), switch (endpoint.type()) {
                    case SMB -> config.smb().get(endpoint.connection());
                    case SFTP -> config.sftp().get(endpoint.connection());
                    case SERVICEBUS -> config.servicebus().get(endpoint.connection());
                    case RABBITMQ -> config.rabbitmq().connections().get(endpoint.connection());
                    case IBMMQ -> config.ibmmq().connections().get(endpoint.connection());
                }))
                .toList();
    }
}
