package io.github.tokitaari.omb.deadletter;

import java.util.List;

/** Read access to one dead-letter endpoint. */
interface DeadLetterStore {

    /** Up to {@code limit} messages, oldest first, without removing them. */
    List<DeadLetter> list(int limit);

    /**
     * Removes the message with this id, but only if {@code action} completes; if it throws, the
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
