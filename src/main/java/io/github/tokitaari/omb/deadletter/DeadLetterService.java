package io.github.tokitaari.omb.deadletter;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import io.github.tokitaari.omb.bridge.BridgeRoutes;
import io.github.tokitaari.omb.bridge.DeadLetterDetails;
import io.github.tokitaari.omb.bridge.MessagingConnections;
import io.github.tokitaari.omb.config.BridgeRouteDefinition;
import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.OmbProperties;
import org.apache.camel.Exchange;
import org.apache.camel.ProducerTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lists, resends and deletes dead letters per route.
 *
 * <p>Resending writes the message back to the route's source, where it is processed again like a
 * new message (at the end of the queue, so after messages that arrived meanwhile). The message
 * is only removed from the dead-letter endpoint once the source accepted it; if the process dies
 * in between, it is in both places and may be delivered twice.
 */
public class DeadLetterService {

    private static final Logger LOG = LoggerFactory.getLogger(DeadLetterService.class);

    /** The stores of one configuration; rebuilt when the active configuration changes. */
    private record Stores(OmbProperties config, Map<String, DeadLetterStore> byRoute) {
    }

    private final Supplier<OmbProperties> configuration;
    private final ProducerTemplate producer;
    private final MessagingConnections connections;
    private volatile Stores stores;

    public DeadLetterService(Supplier<OmbProperties> configuration, ProducerTemplate producer,
            MessagingConnections connections) {
        this.configuration = configuration;
        this.producer = producer;
        this.connections = connections;
    }

    private Map<String, DeadLetterStore> stores() {
        OmbProperties properties = configuration.get();
        Stores current = stores;
        if (current != null && current.config() == properties) {
            return current.byRoute();
        }
        Map<String, DeadLetterStore> byRoute = new HashMap<>();
        for (BridgeRouteDefinition route : properties.routes()) {
            EndpointDefinition deadLetter = route.deadLetter();
            if (deadLetter == null) {
                continue;
            }
            byRoute.put(route.id(), switch (deadLetter.type()) {
                // The connection the dead-letter endpoint names: the default one or a named one.
                case IBMMQ -> new IbmMqDeadLetterStore(connections.ibmMq(deadLetter, properties).factory(),
                        deadLetter.queue());
                case RABBITMQ -> new RabbitMqDeadLetterStore(connections.rabbit(deadLetter, properties).factory(),
                        deadLetter.queue());
                case SMB -> new SmbDeadLetterStore(properties.smb().get(deadLetter.connection()), deadLetter.directory());
                case SERVICEBUS -> new ServiceBusDeadLetterStore(properties.servicebus().get(deadLetter.connection()),
                        deadLetter.queue());
            });
        }
        current = new Stores(properties, Map.copyOf(byRoute));
        stores = current;
        return current.byRoute();
    }

    /** Whether the route exists and has a dead-letter endpoint. */
    public boolean hasDeadLetters(String routeId) {
        return stores().containsKey(routeId);
    }

    /** Up to {@code limit} dead letters of the route, oldest first; nothing is removed. */
    public List<DeadLetter> list(String routeId, int limit) {
        return store(routeId).list(limit);
    }

    /**
     * Whether dead letters of the route can be resent: not to a Service Bus topic, which would deliver
     * the message to every subscription instead of only the route's.
     */
    public boolean canResend(String routeId) {
        return configuration.get().routes().stream().filter(r -> r.id().equals(routeId)).findFirst()
                .map(r -> r.source().type() != io.github.tokitaari.omb.config.EndpointType.SERVICEBUS
                        || r.source().topic() == null)
                .orElse(false);
    }

    /** Sends the dead letter back to the route's source and then removes it. */
    public void resend(String routeId, String id) {
        DeadLetterStore store = store(routeId);
        if (!canResend(routeId)) {
            throw new IllegalArgumentException("dead letters of route " + routeId + " cannot be resent: the source is a"
                    + " Service Bus topic, and resending would reach every subscription; delete them or send them"
                    + " to the topic yourself");
        }
        boolean found;
        try {
            found = store.take(id, deadLetter -> {
                Exchange exchange = producer.send(BridgeRoutes.resendEndpoint(routeId), e -> {
                    e.getMessage().setBody(deadLetter.text() ? deadLetter.bodyText() : deadLetter.body());
                    deadLetter.headers().forEach((name, value) -> {
                        if (name.startsWith(DeadLetterDetails.PREFIX)) {
                            e.getMessage().setHeader(name, value);
                        }
                    });
                    // An SMB dead letter is identified by its file name; keep it when writing back.
                    if (!deadLetter.headers().containsKey(DeadLetterDetails.FILE_NAME)
                            && store instanceof SmbDeadLetterStore) {
                        e.getMessage().setHeader(DeadLetterDetails.FILE_NAME, deadLetter.id());
                    }
                });
                if (exchange.getException() != null) {
                    throw exchange.getException();
                }
            });
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("resending dead letter " + id + " of route " + routeId + " failed", e);
        }
        if (!found) {
            throw new DeadLetterNotFoundException("no dead letter " + id + " for route " + routeId);
        }
        LOG.info("Resent dead letter {} of route {} to its source", id, routeId);
    }

    /** Dead letters checked per route and run of the retention job; the rest follow in the next run. */
    static final int EXPIRE_BATCH = 1000;

    /** The retention of the route's dead letters, or null if they are kept. */
    public java.time.Duration retention(String routeId) {
        return configuration.get().routes().stream().filter(r -> r.id().equals(routeId) && r.deadLetter() != null)
                .findFirst().map(r -> r.deadLetter().retention()).orElse(null);
    }

    /**
     * Deletes the route's dead letters parked before {@code cutoff}. Dead letters without a known
     * parking time, or that can only be addressed by their position in the queue, are kept.
     *
     * @return how many were deleted
     */
    public int expire(String routeId, java.time.Instant cutoff) {
        DeadLetterStore store = store(routeId);
        int expired = 0;
        for (DeadLetter deadLetter : store.list(EXPIRE_BATCH)) {
            if (deadLetter.parkedAt() == null || !deadLetter.parkedAt().isBefore(cutoff)
                    || deadLetter.id().startsWith("position-")) {
                continue;
            }
            try {
                if (store.take(deadLetter.id(), message -> { })) {
                    expired++;
                }
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException("deleting expired dead letter " + deadLetter.id() + " of route "
                        + routeId + " failed", e);
            }
        }
        if (expired > 0) {
            LOG.info("Deleted {} expired dead letter(s) of route {}", expired, routeId);
        }
        return expired;
    }

    /** Removes the dead letter for good. */
    public void delete(String routeId, String id) {
        boolean found;
        try {
            found = store(routeId).take(id, deadLetter -> { });
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("deleting dead letter " + id + " of route " + routeId + " failed", e);
        }
        if (!found) {
            throw new DeadLetterNotFoundException("no dead letter " + id + " for route " + routeId);
        }
        LOG.info("Deleted dead letter {} of route {}", id, routeId);
    }

    private DeadLetterStore store(String routeId) {
        DeadLetterStore store = stores().get(routeId);
        if (store == null) {
            throw new DeadLetterNotFoundException("route " + routeId + " does not exist or has no dead-letter endpoint");
        }
        return store;
    }
}
