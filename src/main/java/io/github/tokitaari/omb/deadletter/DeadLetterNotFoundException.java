package io.github.tokitaari.omb.deadletter;

/** The route, or the message in its dead-letter endpoint, does not exist (any more). */
public class DeadLetterNotFoundException extends RuntimeException {

    public DeadLetterNotFoundException(String message) {
        super(message);
    }
}
