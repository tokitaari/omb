package io.github.tokitaari.omb.deadletter;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import io.github.tokitaari.omb.bridge.BridgeRoutes;
import io.github.tokitaari.omb.bridge.DeadLetterDetails;
import io.github.tokitaari.omb.bridge.MessagingConnections;
import io.github.tokitaari.omb.config.BridgeRouteDefinition;
import io.github.tokitaari.omb.config.DeadLetterSharing;
import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.history.MessageEvent;
import io.github.tokitaari.omb.history.MessageHistory;
import org.apache.camel.Exchange;
import org.apache.camel.ProducerTemplate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lists, resends and deletes dead letters for each route.
 *
 * <p>Routes can share a dead-letter queue. Then each route sees, resends, deletes and expires only
 * the messages whose header {@code ombDeadLetterRoute} names it. The service does not touch
 * messages that name none of the sharing routes. It only counts them ({@link #unassigned}).
 *
 * <p>A resend writes the message back to the source of the route. There, the bridge processes it
 * again like a new message, at the end of the queue (after messages that arrived in the meantime).
 * The service removes the message from the dead-letter endpoint only after the source accepted it.
 * If the process stops between the two steps, the message is in the two places. Then the bridge
 * can deliver it twice.
 */
public class DeadLetterService {

    private static final Logger LOG = LoggerFactory.getLogger(DeadLetterService.class);

    /** The stores of one configuration; rebuilt when the active configuration changes. */
    private record Stores(OmbProperties config, Map<String, DeadLetterStore> byRoute, DeadLetterSharing sharing) {
    }

    private final Supplier<OmbProperties> configuration;
    private final ProducerTemplate producer;
    private final MessagingConnections connections;
    private final MessageHistory history;
    private volatile Stores stores;

    public DeadLetterService(Supplier<OmbProperties> configuration, ProducerTemplate producer,
            MessagingConnections connections, MessageHistory history) {
        this.history = history;
        this.configuration = configuration;
        this.producer = producer;
        this.connections = connections;
    }

    private synchronized Stores current() {
        OmbProperties properties = configuration.get();
        Stores current = stores;
        if (current != null && current.config() == properties) {
            return current;
        }
        DeadLetterSharing sharing = DeadLetterSharing.of(properties.routes());
        Map<String, DeadLetterStore> byRoute = new HashMap<>();
        for (BridgeRouteDefinition route : properties.routes()) {
            EndpointDefinition deadLetter = route.deadLetter();
            if (deadLetter == null) {
                continue;
            }
            RouteFilter filter = sharing.isShared(route.id())
                    ? RouteFilter.shared(route.id(), sharing.group(route.id()))
                    : RouteFilter.ALL;
            byRoute.put(route.id(), switch (deadLetter.type()) {
                // The connection the dead-letter endpoint names: the default one or a named one.
                case IBMMQ -> new IbmMqDeadLetterStore(connections.ibmMq(deadLetter, properties).factory(),
                        deadLetter.queue(), filter);
                case RABBITMQ -> new RabbitMqDeadLetterStore(connections.rabbit(deadLetter, properties).factory(),
                        deadLetter.queue(), filter);
                // Never shared: refused by the configuration.
                case SMB, SFTP -> new FileDeadLetterStore(
                        () -> io.github.tokitaari.omb.files.FileShare.open(properties, deadLetter),
                        io.github.tokitaari.omb.files.FileShare.directory(deadLetter));
                case SERVICEBUS -> new ServiceBusDeadLetterStore(properties.servicebus().get(deadLetter.connection()),
                        deadLetter.queue(), filter);
            });
        }
        Stores replaced = stores;
        current = new Stores(properties, Map.copyOf(byRoute), sharing);
        stores = current;
        if (replaced != null) {
            // The stores of the old configuration hold open connections (Service Bus).
            replaced.byRoute().values().forEach(DeadLetterStore::close);
        }
        return current;
    }

    /** Closes the connections of the stores when the bridge stops. */
    @jakarta.annotation.PreDestroy
    public synchronized void close() {
        Stores current = stores;
        stores = null;
        if (current != null) {
            current.byRoute().values().forEach(DeadLetterStore::close);
        }
    }

    private Map<String, DeadLetterStore> stores() {
        return current().byRoute();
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
     * Whether you can resend dead letters of the route. Not to a Service Bus topic: the topic
     * delivers the message to each subscription, not only to the subscription of the route.
     */
    public boolean canResend(String routeId) {
        return configuration.get().routes().stream().filter(r -> r.id().equals(routeId)).findFirst()
                .map(r -> r.source().type() != io.github.tokitaari.omb.config.EndpointType.SERVICEBUS
                        || r.source().topic() == null)
                .orElse(false);
    }

    /** Sends the dead letter back to the route's source and then removes it. The message history gets the user name. */
    public void resend(String routeId, String id, String username) {
        DeadLetterStore store = store(routeId);
        if (!canResend(routeId)) {
            throw new IllegalArgumentException("dead letters of route " + routeId + " cannot be resent: the source is a"
                    + " Service Bus topic. A resend goes to every subscription. Delete them, or send them"
                    + " to the topic yourself");
        }
        String[] newMessageId = new String[1];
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
                    // A dead letter in a folder is identified by its file name; keep it when writing back.
                    if (!deadLetter.headers().containsKey(DeadLetterDetails.FILE_NAME)
                            && store instanceof FileDeadLetterStore) {
                        e.getMessage().setHeader(DeadLetterDetails.FILE_NAME, deadLetter.id());
                    }
                });
                if (exchange.getException() != null) {
                    throw exchange.getException();
                }
                newMessageId[0] = BridgeRoutes.resentMessageId(exchange);
            });
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("resending dead letter " + id + " of route " + routeId + " failed", e);
        }
        if (!found) {
            throw new DeadLetterNotFoundException("no dead letter " + id + " for route " + routeId);
        }
        history.recordDeadLetterAction(MessageEvent.Type.RESENT, routeId, id, username, newMessageId[0]);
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
                    // A file can have such a name, and its name identifies it.
                    || deadLetter.id().startsWith("position-") && !(store instanceof FileDeadLetterStore)) {
                continue;
            }
            try {
                if (store.take(deadLetter.id(), message -> { })) {
                    expired++;
                    history.recordDeadLetterAction(MessageEvent.Type.EXPIRED, routeId, deadLetter.id(), "system", null);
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

    /** The other routes whose dead letters are parked in the same queue, in configuration order. */
    public List<String> sharedWith(String routeId) {
        return current().sharing().sharedWith(routeId);
    }

    /**
     * The messages in the shared dead-letter queue of the route that belong to none of the sharing
     * routes (no or an unknown {@code ombDeadLetterRoute}). 0 if the queue is only for this route.
     * Counts not more than {@value DeadLetterStore#MAX_SCAN} messages.
     */
    public int unassigned(String routeId) {
        return store(routeId).countUnassigned();
    }

    /** One dead letter of the route, without removing it. */
    public DeadLetter find(String routeId, String id) {
        return store(routeId).find(id)
                .orElseThrow(() -> new DeadLetterNotFoundException("no dead letter " + id + " for route " + routeId));
    }

    /** Removes the dead letter for good. The message history gets the user name. */
    public void delete(String routeId, String id, String username) {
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
        history.recordDeadLetterAction(MessageEvent.Type.DELETED, routeId, id, username, null);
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
