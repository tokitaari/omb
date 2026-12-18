package io.github.tokitaari.omb.deadletter;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.rabbitmq.client.AMQP;
import com.rabbitmq.client.Channel;
import com.rabbitmq.client.GetResponse;
import io.github.tokitaari.omb.bridge.DeadLetterDetails;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;

/**
 * Dead letters in a RabbitMQ queue. RabbitMQ cannot browse. Thus the store gets messages without
 * acknowledgement, and then rejects them with requeue. This puts them back at their original position.
 * A close of the channel is not sufficient: Spring caches channels, so they stay unacknowledged.
 */
class RabbitMqDeadLetterStore implements DeadLetterStore {

    private final ConnectionFactory connectionFactory;
    private final String queue;
    private final RouteFilter filter;

    RabbitMqDeadLetterStore(ConnectionFactory connectionFactory, String queue, RouteFilter filter) {
        this.connectionFactory = connectionFactory;
        this.queue = queue;
        this.filter = filter;
    }

    @Override
    public List<DeadLetter> list(int limit) {
        List<DeadLetter> result = new ArrayList<>();
        scan(deadLetter -> {
            if (filter.accepts(deadLetter.headers())) {
                result.add(deadLetter);
            }
            return result.size() < limit;
        });
        return result;
    }

    @Override
    public int countUnassigned() {
        if (!filter.shared()) {
            return 0;
        }
        int[] count = {0};
        scan(deadLetter -> {
            if (filter.unassigned(deadLetter.headers())) {
                count[0]++;
            }
            return true;
        });
        return count[0];
    }

    /** Fetches up to {@link #MAX_SCAN} messages in order while {@code visitor} returns true, then returns all of them. */
    private void scan(java.util.function.Predicate<DeadLetter> visitor) {
        try (var connection = connectionFactory.createConnection();
                Channel channel = connection.createChannel(false)) {
            long lastTag = -1;
            try {
                GetResponse response;
                int position = 0;
                while (position < MAX_SCAN && (response = channel.basicGet(queue, false)) != null) {
                    position++;
                    lastTag = response.getEnvelope().getDeliveryTag();
                    if (!visitor.test(toDeadLetter(response, position))) {
                        break;
                    }
                }
            } finally {
                requeue(channel, lastTag);
            }
        } catch (Exception e) {
            throw new IllegalStateException("cannot read RabbitMQ queue " + queue, e);
        }
    }

    @Override
    public boolean take(String id, Action action) throws Exception {
        DeadLetterStore.checkId(id);
        try (var connection = connectionFactory.createConnection();
                Channel channel = connection.createChannel(false)) {
            long lastTag = -1;
            try {
                GetResponse response;
                int position = 0;
                while (position < MAX_SCAN && (response = channel.basicGet(queue, false)) != null) {
                    position++;
                    long tag = response.getEnvelope().getDeliveryTag();
                    DeadLetter deadLetter = toDeadLetter(response, position);
                    if (deadLetter.id().equals(id) && filter.accepts(deadLetter.headers())) {
                        try {
                            action.accept(deadLetter);
                        } catch (Exception e) {
                            lastTag = tag;
                            throw e;
                        }
                        channel.basicAck(tag, false);
                        return true;
                    }
                    lastTag = tag;
                }
                return false;
            } finally {
                requeue(channel, lastTag);
            }
        }
    }

    /** Returns all messages fetched so far on this channel and not acknowledged to the queue. */
    private static void requeue(Channel channel, long lastTag) throws java.io.IOException {
        if (lastTag >= 0) {
            channel.basicNack(lastTag, true, true);
        }
    }

    private static DeadLetter toDeadLetter(GetResponse response, int position) {
        AMQP.BasicProperties properties = response.getProps();
        Map<String, String> headers = new HashMap<>();
        if (properties.getHeaders() != null) {
            properties.getHeaders().forEach((key, value) -> {
                if (value != null) {
                    headers.put(key, value.toString());
                }
            });
        }
        String id = headers.get(DeadLetterDetails.ID);
        if (id == null) {
            id = properties.getMessageId();
        }
        if (id == null) {
            // Without any id the message is addressed by its position in the queue.
            id = "position-" + position;
        }
        String contentType = properties.getContentType();
        boolean text = contentType != null && contentType.startsWith("text/");
        java.time.Instant parkedAt = DeadLetter.parkedAt(headers,
                properties.getTimestamp() == null ? null : properties.getTimestamp().toInstant());
        return new DeadLetter(id, response.getBody(), text, headers, parkedAt);
    }
}
