package io.github.tokitaari.omb.deadletter;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import io.github.tokitaari.omb.bridge.DeadLetterDetails;

/**
 * Which messages of a dead-letter endpoint belong to a route. In its own endpoint, a route owns each
 * message ({@link #ALL}). In an endpoint that it shares with other routes, it owns only the messages
 * whose header {@code ombDeadLetterRoute} names it. Messages that name none of the sharing routes
 * are <em>unassigned</em>, and the bridge does not touch them.
 *
 * @param route the route, or null for an endpoint of its own
 * @param group all routes that share the endpoint, the route included
 */
record RouteFilter(String route, List<String> group) {

    static final RouteFilter ALL = new RouteFilter(null, List.of());

    RouteFilter {
        group = List.copyOf(group);
    }

    static RouteFilter shared(String route, List<String> group) {
        return new RouteFilter(route, group);
    }

    boolean shared() {
        return route != null;
    }

    boolean accepts(Map<String, String> headers) {
        return !shared() || route.equals(headers.get(DeadLetterDetails.ROUTE));
    }

    boolean unassigned(Map<String, String> headers) {
        String owner = headers.get(DeadLetterDetails.ROUTE);
        return shared() && (owner == null || !group.contains(owner));
    }

    /** JMS selector for {@link #accepts}; route ids contain no quotes (see BridgeRouteDefinition). */
    String selector() {
        return DeadLetterDetails.ROUTE + " = '" + route + "'";
    }

    /** JMS selector for {@link #unassigned}. */
    String unassignedSelector() {
        return DeadLetterDetails.ROUTE + " IS NULL OR " + DeadLetterDetails.ROUTE + " NOT IN ("
                + group.stream().map(id -> "'" + id + "'").collect(Collectors.joining(", ")) + ")";
    }
}
