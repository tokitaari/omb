package io.github.tokitaari.omb.deadletter;

import static org.assertj.core.api.Assertions.assertThat;

import java.lang.management.ManagementFactory;
import java.time.Duration;

import com.azure.messaging.servicebus.ServiceBusClientBuilder;
import com.azure.messaging.servicebus.ServiceBusMessage;
import com.azure.messaging.servicebus.ServiceBusReceivedMessage;
import com.azure.messaging.servicebus.ServiceBusReceiverClient;
import com.azure.messaging.servicebus.ServiceBusSenderClient;

import io.github.tokitaari.omb.config.ServiceBusConnection;
import io.github.tokitaari.omb.support.ServiceBusInfrastructure;
import org.junit.jupiter.api.Test;

/**
 * Listing Service Bus dead letters many times does not fill the heap: each page view and each
 * overview refresh lists them. The load test found about 0.2 MiB kept for each list, because each
 * call built a client with its own connection. The store now keeps one receiver open; each list
 * still shows all dead letters. See docs/testing/test-catalog.md (T-215).
 */
class ServiceBusDeadLetterStoreMemoryIT {

    private static final int LISTS = 300;

    @Test
    void listingManyTimesKeepsNoConnectionsInTheHeap() {
        ServiceBusDeadLetterStore store = new ServiceBusDeadLetterStore(
                new ServiceBusConnection(ServiceBusInfrastructure.connectionString(), null), "sb.dlq", RouteFilter.ALL);
        // Other tests can leave dead letters in the same queue.
        int others = list(store, 50).size();
        send("memory-1", "memory-2");
        try {
            assertThat(list(store, 50)).hasSize(others + 2);
            // Warm up: classes, thread pools and the first connection are not a leak.
            for (int i = 0; i < 20; i++) {
                list(store, 10);
            }
            long before = heapAfterGc();
            for (int i = 0; i < LISTS; i++) {
                list(store, 10);
            }
            long grown = heapAfterGc() - before;
            // Before the fix: about 60 MiB (0.2 MiB for each list). Allow 10 MiB for noise.
            assertThat(grown).as("heap growth after %d lists, bytes", LISTS).isLessThan(10L * 1024 * 1024);
            // The open receiver peeks from the start of the queue each time.
            assertThat(list(store, 50)).hasSize(others + 2);
        } finally {
            store.close();
            removeOwnMessages();
        }
    }

    /**
     * Lists with a short pause. The emulator throttles a namespace with many requests
     * ({@code Please wait 10 seconds and try again}). Then the test tries the list again after 10 s.
     */
    private static java.util.List<DeadLetter> list(ServiceBusDeadLetterStore store, int limit) {
        for (int attempt = 1; ; attempt++) {
            try {
                Thread.sleep(10);
                return store.list(limit);
            } catch (IllegalStateException e) {
                boolean throttled = e.getCause() != null
                        && String.valueOf(e.getCause().getMessage()).contains("throttled");
                if (attempt == 3 || !throttled) {
                    throw e;
                }
                sleep(10_000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        }
    }

    private static void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static ServiceBusClientBuilder client() {
        return new ServiceBusClientBuilder().connectionString(ServiceBusInfrastructure.connectionString());
    }

    private static void send(String... bodies) {
        try (ServiceBusSenderClient sender = client().sender().queueName("sb.dlq").buildClient()) {
            for (String body : bodies) {
                sender.sendMessage(new ServiceBusMessage(body));
            }
        }
    }

    /** Other tests use the same queue: remove only the messages of this test. */
    private static void removeOwnMessages() {
        try (ServiceBusReceiverClient receiver = client().receiver().queueName("sb.dlq").buildClient()) {
            for (ServiceBusReceivedMessage message : receiver.receiveMessages(50, Duration.ofSeconds(3))) {
                if (message.getBody().toString().startsWith("memory-")) {
                    receiver.complete(message);
                } else {
                    receiver.abandon(message);
                }
            }
        }
    }

    private static long heapAfterGc() {
        for (int i = 0; i < 3; i++) {
            System.gc();
            sleep(200);
        }
        return ManagementFactory.getMemoryMXBean().getHeapMemoryUsage().getUsed();
    }
}
