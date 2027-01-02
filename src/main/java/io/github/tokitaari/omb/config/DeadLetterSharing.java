package io.github.tokitaari.omb.config;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Which routes park their dead letters in the same place: the same system, connection and queue
 * (or directory). Routes that share a dead-letter queue must see only their own dead letters.
 * The header {@code ombDeadLetterRoute} tells them apart.
 *
 * <p>Two named connections that point to the same broker are not the same for this class. Thus
 * routes that share a queue must use the same connection name.
 */
public final class DeadLetterSharing {

    /** Per route with a dead-letter endpoint: all routes using that endpoint, in configuration order. */
    private final Map<String, List<String>> groups;
    private final Map<String, List<String>> byPlace;

    private DeadLetterSharing(Map<String, List<String>> byPlace) {
        this.byPlace = byPlace;
        Map<String, List<String>> groups = new HashMap<>();
        byPlace.values().forEach(ids -> ids.forEach(id -> groups.put(id, ids)));
        this.groups = Map.copyOf(groups);
    }

    /** Finds the routes that share a dead-letter endpoint. */
    public static DeadLetterSharing of(List<BridgeRouteDefinition> routes) {
        Map<String, List<String>> byPlace = new LinkedHashMap<>();
        for (BridgeRouteDefinition route : routes) {
            String place = route.deadLetter() == null ? null : place(route.deadLetter());
            if (place != null) {
                byPlace.computeIfAbsent(place, p -> new ArrayList<>()).add(route.id());
            }
        }
        Map<String, List<String>> copy = new LinkedHashMap<>();
        byPlace.forEach((place, ids) -> copy.put(place, List.copyOf(ids)));
        return new DeadLetterSharing(copy);
    }

    /** Whether another route parks its dead letters in the same place as this route. */
    public boolean isShared(String routeId) {
        return group(routeId).size() > 1;
    }

    /** The other routes that park their dead letters in the same place, in configuration order. */
    public List<String> sharedWith(String routeId) {
        return group(routeId).stream().filter(id -> !id.equals(routeId)).toList();
    }

    /** All routes that park their dead letters in the same place as this route, the route included. */
    public List<String> group(String routeId) {
        return groups.getOrDefault(routeId, List.of(routeId));
    }

    /**
     * Refuses an SMB or SFTP directory that several routes use for dead letters. A file has no route, so it is
     * not possible to tell their dead letters apart.
     */
    void checkDirectories() {
        byPlace.forEach((place, ids) -> {
            if ((place.startsWith("smb|") || place.startsWith("sftp|")) && ids.size() > 1) {
                throw new IllegalArgumentException("routes " + String.join(" and ", ids.stream()
                        .map(id -> "'" + id + "'").toList()) + " park dead letters in the same "
                        + place.substring(0, place.indexOf('|')).toUpperCase(Locale.ROOT) + " directory; files"
                        + " carry no route, so each route needs its own dead-letter directory");
            }
        });
    }

    /**
     * Where the endpoint parks messages, or null if it is not a listable place (a RabbitMQ
     * exchange without queue). IBM MQ and RabbitMQ names and SFTP paths are case-sensitive;
     * Service Bus entity names and SMB paths are not.
     */
    static String place(EndpointDefinition endpoint) {
        return switch (endpoint.type()) {
            case IBMMQ, RABBITMQ -> EndpointDefinition.isBlank(endpoint.queue()) ? null
                    : endpoint.type().name() + "|" + NamedConnections.nameOf(endpoint) + "|" + endpoint.queue().trim();
            case SERVICEBUS -> EndpointDefinition.isBlank(endpoint.queue()) ? null
                    : "servicebus|" + endpoint.connection() + "|" + endpoint.queue().trim().toLowerCase(Locale.ROOT);
            case SMB -> "smb|" + endpoint.connection() + "|" + endpoint.directory().replace('/', '\\')
                    .replaceAll("^\\\\+|\\\\+$", "").toLowerCase(Locale.ROOT);
            case SFTP -> "sftp|" + endpoint.connection() + "|" + SftpPaths.normalize(endpoint.directory());
        };
    }
}
