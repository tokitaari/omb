package io.github.tokitaari.omb.ui;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import io.github.tokitaari.omb.bridge.DeadLetterDetails;
import io.github.tokitaari.omb.config.BridgeRouteDefinition;
import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.OmbProperties;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.camel.CamelContext;
import org.apache.camel.ServiceStatus;
import org.springframework.boot.health.actuate.endpoint.CompositeHealthDescriptor;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;

/** What the overview page shows: routes with status and counters, and connection health. */
public class RouteOverview {

    /** Counters are since the start of this process. */
    public record RouteView(String id, String source, String target, String deadLetter, String status,
            long succeeded, long failed, long deadLettered) {

        public boolean running() {
            return "Started".equals(status);
        }
    }

    /** Health components that describe connections to other systems. */
    private static final Set<String> CONNECTIONS = Set.of("rabbit", "jms", "db", "smb", "sftp", "rabbitConnections",
            "ibmmqConnections");

    private final Supplier<OmbProperties> properties;
    private final CamelContext camel;
    private final MeterRegistry meters;
    private final HealthEndpoint health;
    private final Map<String, io.github.tokitaari.omb.config.TlsSettings> defaultTls;

    public RouteOverview(Supplier<OmbProperties> properties, CamelContext camel, MeterRegistry meters, HealthEndpoint health) {
        this(properties, camel, meters, health, Map.of());
    }

    /** @param defaultTls TLS of the default connections from the deployment settings, for example {@code rabbitmq:default} */
    public RouteOverview(Supplier<OmbProperties> properties, CamelContext camel, MeterRegistry meters, HealthEndpoint health,
            Map<String, io.github.tokitaari.omb.config.TlsSettings> defaultTls) {
        this.defaultTls = defaultTls;
        this.properties = properties;
        this.camel = camel;
        this.meters = meters;
        this.health = health;
    }

    /** Each route with its endpoints, state and message counts. */
    public List<RouteView> routes() {
        List<RouteView> views = new ArrayList<>();
        for (BridgeRouteDefinition route : properties.get().routes()) {
            ServiceStatus status = camel.getRouteController().getRouteStatus(route.id());
            long deadLettered = count(DeadLetterDetails.METRIC, "route", route.id());
            // Camel counts a message moved to the dead-letter endpoint as a completed exchange.
            long delivered = Math.max(0, count("camel.exchanges.succeeded", "routeId", route.id()) - deadLettered);
            views.add(new RouteView(route.id(), describe(route.source()), describe(route.target()),
                    route.deadLetter() == null ? null : describe(route.deadLetter()),
                    status == null ? "Unknown" : status.name(),
                    delivered,
                    count("camel.exchanges.failed", "routeId", route.id()),
                    deadLettered));
        }
        return views;
    }

    /** Connections that use TLS with {@code verify-hostname: false}, sorted, for example {@code rabbitmq:partner}. */
    public List<String> withoutHostnameCheck() {
        java.util.TreeSet<String> names = new java.util.TreeSet<>();
        defaultTls.forEach((name, tls) -> addIfUnchecked(names, name, tls));
        OmbProperties config = properties.get();
        config.rabbitmq().connections().forEach((name, c) -> addIfUnchecked(names, "rabbitmq:" + name, c.tls()));
        config.ibmmq().connections().forEach((name, c) -> addIfUnchecked(names, "ibmmq:" + name, c.tls()));
        return List.copyOf(names);
    }

    private static void addIfUnchecked(java.util.Set<String> names, String name,
            io.github.tokitaari.omb.config.TlsSettings tls) {
        if (io.github.tokitaari.omb.config.TlsSettings.on(tls) && !tls.verifyHostname()) {
            names.add(name);
        }
    }

    /** Connection name to status, for example {@code rabbit -> UP}. */
    public Map<String, String> connections() {
        Map<String, String> result = new LinkedHashMap<>();
        if (health.health() instanceof CompositeHealthDescriptor all) {
            all.getComponents().forEach((name, component) -> {
                if (!CONNECTIONS.contains(name) || "smb".equals(name) && properties.get().smb().isEmpty()
                        || "sftp".equals(name) && properties.get().sftp().isEmpty()) {
                    return;
                }
                if (name.endsWith("Connections")) {
                    // One entry for each named connection that routes use, for example rabbitmq:partner -> UP.
                    String system = name.startsWith("rabbit") ? "rabbitmq:" : "ibmmq:";
                    if (component instanceof org.springframework.boot.health.actuate.endpoint.IndicatedHealthDescriptor named) {
                        named.getDetails().forEach((connection, status) -> result.put(system + connection,
                                String.valueOf(status).startsWith("UP") ? "UP" : "DOWN"));
                    }
                    return;
                }
                result.put(name, component.getStatus().getCode());
            });
        }
        return result;
    }

    /** A short text for the endpoint, for example {@code rabbitmq:orders}. */
    public static String describe(EndpointDefinition endpoint) {
        return switch (endpoint.type()) {
            case IBMMQ -> "ibmmq:" + named(endpoint) + endpoint.queue();
            case RABBITMQ -> endpoint.exchange().isEmpty()
                    ? "rabbitmq:" + named(endpoint) + endpoint.publishRoutingKey()
                    : "rabbitmq:" + named(endpoint) + endpoint.exchange() + "/" + endpoint.publishRoutingKey();
            case SMB, SFTP -> endpoint.type().name().toLowerCase() + ":" + endpoint.connection() + ":" + endpoint.directory();
            case SERVICEBUS -> "servicebus:" + endpoint.connection() + ":" + (endpoint.queue() != null
                    ? endpoint.queue()
                    : endpoint.topic() + (endpoint.subscription() == null ? "" : "/" + endpoint.subscription()));
        };
    }

    /** {@code partner:} for an endpoint on a named connection; nothing for the default connection. */
    private static String named(EndpointDefinition endpoint) {
        return io.github.tokitaari.omb.config.NamedConnections.usesDefault(endpoint)
                ? "" : io.github.tokitaari.omb.config.NamedConnections.nameOf(endpoint) + ":";
    }

    private long count(String meter, String tag, String value) {
        Counter counter = meters.find(meter).tag(tag, value).counter();
        if (counter != null) {
            return (long) counter.count();
        }
        // Camel can register its counters as function counters.
        var functionCounter = meters.find(meter).tag(tag, value).functionCounter();
        return functionCounter == null ? 0 : (long) functionCounter.count();
    }
}
