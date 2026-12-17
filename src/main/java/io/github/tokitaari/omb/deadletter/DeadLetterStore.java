package io.github.tokitaari.omb.deadletter;

import java.util.List;

/**
 * Access to the dead letters of one route in its dead-letter endpoint. If the endpoint is shared
 * with other routes, the store only sees the route's own messages (see {@link RouteFilter}).
 */
interface DeadLetterStore {

    /** Frees the connections of the store; called when the configuration that made it is replaced. */
    default void close() {
    }

    /** Upper bound of messages inspected in one call when the endpoint cannot filter by itself. */
    int MAX_SCAN = 10_000;

    /** Up to {@code limit} of the route's messages, oldest first, without removing them. */
    List<DeadLetter> list(int limit);

    /** The route's message with this id, without removing it; looks at most at {@link #MAX_SCAN} messages. */
    default java.util.Optional<DeadLetter> find(String id) {
        checkId(id);
        return list(MAX_SCAN).stream().filter(deadLetter -> deadLetter.id().equals(id)).findFirst();
    }

    /**
     * Messages in a shared endpoint that belong to none of the sharing routes; 0 for an endpoint
     * of the route's own. Counts at most {@link #MAX_SCAN} messages.
     */
    int countUnassigned();

    /**
     * Removes the route's message with this id, but only if {@code action} completes; if it throws, the
     * message stays where it is.
     *
     * @return false if there is no such message
     */
    boolean take(String id, Action action) throws Exception;

    @FunctionalInterface
    interface Action {
        void accept(DeadLetter deadLetter) throws Exception;
    }

    /** Ids are used in JMS selectors and file paths, so only safe characters are accepted. */
    static String checkId(String id) {
        if (id == null || id.isBlank() || id.length() > 255 || !id.matches("[A-Za-z0-9._:\\- ]+")
                || id.startsWith(".") || id.contains("..")) {
            throw new IllegalArgumentException("invalid dead-letter id");
        }
        return id;
    }
}
