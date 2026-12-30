package io.github.tokitaari.omb.bridge;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

import org.apache.camel.Exchange;
import org.apache.camel.Message;

/**
 * The key of a message for duplicate detection. The bridge also sends this key as the message id to
 * RabbitMQ and Service Bus. Thus a copy of a message has the same id at the next route.
 */
final class SourceMessageIds {

    /** The id column has 100 characters. */
    private static final int MAX_LENGTH = 100;

    private SourceMessageIds() {
    }

    /**
     * Gives the id that the source system gave the message. A message without an id gets the id of
     * its exchange. Thus a retry of the same exchange has the same key, but a new message never does.
     */
    static String key(Exchange exchange) {
        String id = fullId(exchange);
        // The bridge stores long ids (for example file paths) as a hash.
        return id.length() <= MAX_LENGTH ? id : "sha256:" + sha256(id);
    }

    /** The id as in {@link #key}, but a long id stays as it is. Thus a user can search for a file name. */
    static String fullId(Exchange exchange) {
        Message message = exchange.getMessage();
        String id = message.getHeader("JMSMessageID", String.class);
        if (id == null) {
            id = message.getHeader("CamelSpringRabbitmqMessageId", String.class);
        }
        if (id == null) {
            id = message.getHeader("CamelAzureServiceBusMessageId", String.class);
        }
        if (id == null) {
            // A RabbitMQ message from an earlier bridge has no message id, but it has this header.
            String header = message.getHeader(ReliableRabbitSender.SOURCE_MESSAGE_ID, String.class);
            id = header == null || header.isBlank() ? null : header;
        }
        if (id == null && message.getHeader(Exchange.FILE_NAME_CONSUMED) != null) {
            // A file is identified by name, modification time and size; a changed file is a new message.
            id = "file:" + message.getHeader(Exchange.FILE_NAME_CONSUMED) + ":"
                    + message.getHeader(Exchange.FILE_LAST_MODIFIED, Long.class) + ":"
                    + message.getHeader(Exchange.FILE_LENGTH, Long.class);
        }
        return id == null ? "no-id:" + exchange.getExchangeId() : id;
    }

    private static String sha256(String value) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
