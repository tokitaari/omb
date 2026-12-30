package io.github.tokitaari.omb.history;

import java.time.Instant;

/**
 * One record of the message history. It has no message content, no headers and no error text,
 * because an error text can contain a part of the message.
 *
 * @param at              when it occurred
 * @param processingId    connects all records of one message that the bridge read one time
 * @param routeId         the route
 * @param type            what occurred
 * @param messageId       the id of the message at its source
 * @param targetMessageId the id of the message at its target, or the file name
 * @param correlationId   the correlation id that the source message has, or null
 * @param source          the source of the route at that time
 * @param target          where the message went, or null
 * @param sizeBytes       the size of the source message, or null if it is not known
 * @param attempts        how often the bridge tried to deliver the message, or null
 * @param error           the class of the error, or null
 * @param deadLetterId    the id of the dead letter, or null
 * @param username        who resent or deleted the dead letter, or null
 */
public record MessageEvent(Instant at, String processingId, String routeId, Type type, String messageId,
        String targetMessageId, String correlationId, String source, String target, Long sizeBytes, Integer attempts,
        String error, String deadLetterId, String username) {

    /** What occurred to a message. */
    public enum Type {
        /** The bridge read the message from its source. */
        RECEIVED("received"),
        /** The target accepted the message. */
        DELIVERED("delivered"),
        /** The filter of the route did not match, so the bridge dropped the message. */
        FILTERED("filtered"),
        /** The bridge delivered the message before, so it dropped the copy. */
        DUPLICATE("duplicate"),
        /** The delivery failed, and the dead-letter endpoint accepted the message. */
        DEAD_LETTERED("dead-lettered"),
        /** A user sent the dead letter back to its source. */
        RESENT("resent"),
        /** A user deleted the dead letter. */
        DELETED("deleted"),
        /** The bridge deleted the dead letter after its retention. */
        EXPIRED("expired");

        private final String value;

        Type(String value) {
            this.value = value;
        }

        /** The value in the database. */
        public String value() {
            return value;
        }

        /** The type for its value in the database. */
        static Type of(String value) {
            for (Type type : values()) {
                if (type.value.equals(value)) {
                    return type;
                }
            }
            throw new IllegalArgumentException("unknown event " + value);
        }
    }
}
