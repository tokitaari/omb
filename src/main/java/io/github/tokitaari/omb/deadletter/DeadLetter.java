package io.github.tokitaari.omb.deadletter;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * A message parked in a dead-letter endpoint.
 *
 * @param id      identifies the message within its dead-letter endpoint: header
 *                {@code ombDeadLetterId}, otherwise the IBM MQ message id or RabbitMQ
 *                {@code message_id}; for SMB the file name
 * @param body    message body as stored
 * @param text    whether the body is text (IBM MQ text message, RabbitMQ {@code text/*}, any file)
 * @param headers failure details and other application headers
 */
public record DeadLetter(String id, byte[] body, boolean text, Map<String, String> headers) {

    public DeadLetter {
        headers = Map.copyOf(headers);
    }

    /** The body decoded as UTF-8, for display. */
    public String bodyText() {
        return new String(body, StandardCharsets.UTF_8);
    }
}
