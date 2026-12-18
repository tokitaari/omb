package io.github.tokitaari.omb.ui;

import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import java.util.stream.Stream;

import io.github.tokitaari.omb.bridge.MessagingConnections;
import io.github.tokitaari.omb.config.EndpointType;
import io.github.tokitaari.omb.config.NamedConnections;
import io.github.tokitaari.omb.config.OmbProperties;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

/**
 * Checks the named RabbitMQ or IBM MQ connections that the routes of the active configuration use.
 * The {@code rabbit} and {@code jms} indicators of Spring check the default connections. This check
 * is part of readiness, as the default connections are: a route cannot work while its broker is down.
 */
public class NamedConnectionsHealthIndicator implements HealthIndicator {

    private final Supplier<OmbProperties> configuration;
    private final MessagingConnections connections;
    private final EndpointType type;

    public NamedConnectionsHealthIndicator(Supplier<OmbProperties> configuration, MessagingConnections connections,
            EndpointType type) {
        if (type != EndpointType.RABBITMQ && type != EndpointType.IBMMQ) {
            throw new IllegalArgumentException("named connections exist only for rabbitmq and ibmmq");
        }
        this.configuration = configuration;
        this.connections = connections;
        this.type = type;
    }

    @Override
    public Health health() {
        OmbProperties config = configuration.get();
        Health.Builder builder = Health.up();
        for (String name : used(config)) {
            String error = type == EndpointType.RABBITMQ
                    ? checkRabbit(config, name)
                    : checkIbmMq(config, name);
            builder.withDetail(name, error == null ? "UP" : "DOWN: " + error);
            if (error != null) {
                builder.down();
            }
        }
        return builder.build();
    }

    /** The names of the named connections of this type that routes use, sorted. */
    private Set<String> used(OmbProperties config) {
        Set<String> names = new TreeSet<>();
        config.routes().stream()
                .flatMap(route -> Stream.of(route.source(), route.target(), route.deadLetter()))
                .filter(Objects::nonNull)
                .filter(endpoint -> endpoint.type() == type && !NamedConnections.usesDefault(endpoint))
                .forEach(endpoint -> names.add(NamedConnections.nameOf(endpoint)));
        return names;
    }

    private String checkRabbit(OmbProperties config, String name) {
        try (org.springframework.amqp.rabbit.connection.Connection connection = connections
                .rabbit(name, config.rabbitmq().connections().get(name)).factory().createConnection()) {
            return connection.isOpen() ? null : "connection is closed";
        } catch (Exception e) {
            return describe(e);
        }
    }

    private String checkIbmMq(OmbProperties config, String name) {
        // The cached factory hands out its shared connection; closing it here does not close that one.
        try (jakarta.jms.Connection connection = connections
                .ibmMq(name, config.ibmmq().connections().get(name)).factory().createConnection()) {
            connection.getMetaData().getJMSProviderName();
            return null;
        } catch (Exception e) {
            return describe(e);
        }
    }

    private static String describe(Exception e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        return root == e || root.getMessage() == null ? message : message + " (" + root.getMessage() + ")";
    }
}
