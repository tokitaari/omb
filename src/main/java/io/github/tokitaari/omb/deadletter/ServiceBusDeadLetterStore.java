package io.github.tokitaari.omb.deadletter;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.azure.core.util.IterableStream;
import com.azure.messaging.servicebus.ServiceBusReceivedMessage;
import com.azure.messaging.servicebus.ServiceBusReceiverClient;
import com.azure.messaging.servicebus.models.ServiceBusMessageState;
import io.github.tokitaari.omb.bridge.DeadLetterDetails;
import io.github.tokitaari.omb.bridge.ServiceBusSender;
import io.github.tokitaari.omb.config.ServiceBusConnection;

/**
 * Dead letters in an Azure Service Bus queue.
 *
 * <p>Listing peeks, so nothing is locked or removed. Service Bus cannot receive a message by id, so
 * taking one receives the queue in order up to it and <em>defers</em> every message passed on the
 * way. A deferred message stays in the queue, is still listed and is later received directly by its
 * sequence number. Each message is therefore received at most once for scanning, and repeated takes
 * never use up the queue's max delivery count (which would make Service Bus move messages to its own
 * dead-letter queue). Order is kept, because listing is by sequence number.
 */
class ServiceBusDeadLetterStore implements DeadLetterStore {

    private static final int BATCH = 50;
    private static final Duration RECEIVE_WAIT = Duration.ofSeconds(5);

    private final ServiceBusConnection connection;
    private final String queue;
    private final RouteFilter filter;

    ServiceBusDeadLetterStore(ServiceBusConnection connection, String queue, RouteFilter filter) {
        this.connection = connection;
        this.queue = queue;
        this.filter = filter;
    }

    @Override
    public List<DeadLetter> list(int limit) {
        try (ServiceBusReceiverClient receiver = receiver()) {
            List<DeadLetter> result = new ArrayList<>();
            for (ServiceBusReceivedMessage message : peek(receiver, limit, this::accepts)) {
                result.add(toDeadLetter(message));
            }
            return result;
        } catch (RuntimeException e) {
            throw new IllegalStateException("cannot read Service Bus queue " + queue, e);
        }
    }

    @Override
    public int countUnassigned() {
        if (!filter.shared()) {
            return 0;
        }
        try (ServiceBusReceiverClient receiver = receiver()) {
            return peek(receiver, MAX_SCAN, message -> filter.unassigned(headers(message))).size();
        } catch (RuntimeException e) {
            throw new IllegalStateException("cannot read Service Bus queue " + queue, e);
        }
    }

    private boolean accepts(ServiceBusReceivedMessage message) {
        return filter.accepts(headers(message));
    }

    @Override
    public boolean take(String id, Action action) throws Exception {
        DeadLetterStore.checkId(id);
        try (ServiceBusReceiverClient receiver = receiver()) {
            ServiceBusReceivedMessage peeked = peek(receiver, MAX_SCAN, this::accepts).stream()
                    .filter(message -> toDeadLetter(message).id().equals(id)).findFirst().orElse(null);
            if (peeked == null) {
                return false;
            }
            long sequenceNumber = peeked.getSequenceNumber();
            if (peeked.getState() == ServiceBusMessageState.DEFERRED) {
                ServiceBusReceivedMessage message = receiver.receiveDeferredMessage(sequenceNumber);
                if (message == null) {
                    return false;
                }
                // Abandoning a deferred message keeps it deferred.
                return process(receiver, message, action, () -> receiver.abandon(message));
            }
            int received = 0;
            while (received < MAX_SCAN) {
                IterableStream<ServiceBusReceivedMessage> batch = receiver.receiveMessages(BATCH, RECEIVE_WAIT);
                ServiceBusReceivedMessage target = null;
                boolean any = false;
                for (ServiceBusReceivedMessage message : batch) {
                    any = true;
                    received++;
                    if (message.getSequenceNumber() == sequenceNumber) {
                        target = message;
                    } else {
                        // Set aside: still listed, and later taken by its sequence number.
                        receiver.defer(message);
                    }
                }
                if (target != null) {
                    ServiceBusReceivedMessage found = target;
                    return process(receiver, found, action, () -> receiver.defer(found));
                }
                if (!any) {
                    // Gone meanwhile, or locked by someone else.
                    return false;
                }
            }
            return false;
        }
    }

    private static boolean process(ServiceBusReceiverClient receiver, ServiceBusReceivedMessage message,
            Action action, Runnable keep) throws Exception {
        try {
            action.accept(toDeadLetter(message));
        } catch (Exception e) {
            keep.run();
            throw e;
        }
        receiver.complete(message);
        return true;
    }

    /**
     * Up to {@code limit} messages matching {@code wanted} from the start of the queue, active and
     * deferred, by sequence number; at most {@link #MAX_SCAN} messages are looked at.
     */
    private static List<ServiceBusReceivedMessage> peek(ServiceBusReceiverClient receiver, int limit,
            java.util.function.Predicate<ServiceBusReceivedMessage> wanted) {
        List<ServiceBusReceivedMessage> result = new ArrayList<>();
        long next = 0;
        int seen = 0;
        while (result.size() < limit && seen < MAX_SCAN) {
            List<ServiceBusReceivedMessage> batch = new ArrayList<>();
            receiver.peekMessages(Math.min(BATCH, MAX_SCAN - seen), next).forEach(batch::add);
            if (batch.isEmpty()) {
                break;
            }
            seen += batch.size();
            for (ServiceBusReceivedMessage message : batch) {
                if (result.size() < limit && wanted.test(message)) {
                    result.add(message);
                }
            }
            next = batch.get(batch.size() - 1).getSequenceNumber() + 1;
        }
        return result;
    }

    private ServiceBusReceiverClient receiver() {
        // No prefetch: prefetched messages would be locked without being looked at.
        return ServiceBusSender.newBuilder(connection).receiver().queueName(queue).prefetchCount(0)
                .disableAutoComplete().buildClient();
    }

    private static Map<String, String> headers(ServiceBusReceivedMessage message) {
        Map<String, String> headers = new HashMap<>();
        message.getApplicationProperties().forEach((key, value) -> {
            if (value != null) {
                headers.put(key, value.toString());
            }
        });
        return headers;
    }

    static DeadLetter toDeadLetter(ServiceBusReceivedMessage message) {
        Map<String, String> headers = headers(message);
        String id = headers.get(DeadLetterDetails.ID);
        if (id == null || !isSafe(id)) {
            id = message.getMessageId();
        }
        if (id == null || !isSafe(id)) {
            // Sequence numbers are unique and stable within a queue.
            id = "sequence-" + message.getSequenceNumber();
        }
        String contentType = message.getContentType();
        boolean text = contentType != null && contentType.startsWith("text/");
        Instant enqueued = message.getEnqueuedTime() == null ? null : message.getEnqueuedTime().toInstant();
        return new DeadLetter(id, message.getBody().toBytes(), text, headers, DeadLetter.parkedAt(headers, enqueued));
    }

    private static boolean isSafe(String id) {
        try {
            DeadLetterStore.checkId(id);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }
}
