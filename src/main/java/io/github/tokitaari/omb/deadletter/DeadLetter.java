package io.github.tokitaari.omb.deadletter;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;

import io.github.tokitaari.omb.bridge.DeadLetterDetails;

/**
 * A message parked in a dead-letter endpoint.
 *
 * @param id      identifies the message within its dead-letter endpoint: header
 *                {@code ombDeadLetterId}, otherwise the IBM MQ message id or RabbitMQ
 *                {@code message_id}; for SMB the file name
 * @param body    message body as stored
 * @param text    whether the body is text (IBM MQ text message, RabbitMQ {@code text/*}, any file)
 * @param headers  failure details and other application headers
 * @param parkedAt when the message was parked: header {@code ombDeadLetterFailedAt}, otherwise the
 *                 time the dead-letter endpoint records (put time, timestamp, file time); null if unknown
 */
public record DeadLetter(String id, byte[] body, boolean text, Map<String, String> headers, Instant parkedAt) {

    public DeadLetter {
        headers = Map.copyOf(headers);
    }

    /** The parking time from the failure details, otherwise {@code fallback}. */
    static Instant parkedAt(Map<String, String> headers, Instant fallback) {
        String failedAt = headers.get(DeadLetterDetails.FAILED_AT);
        if (failedAt != null) {
            try {
                return Instant.parse(failedAt);
            } catch (DateTimeParseException e) {
                // fall back to the endpoint's time
            }
        }
        return fallback;
    }

    /** The body decoded as UTF-8, for display. */
    public String bodyText() {
        return new String(body, StandardCharsets.UTF_8);
    }
}
