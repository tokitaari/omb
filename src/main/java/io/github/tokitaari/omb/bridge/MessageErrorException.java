package io.github.tokitaari.omb.bridge;

/**
 * A failure caused by the message itself, for example a transform that cannot be applied to its
 * body or a file name SMB refuses. Retrying cannot help, so the message is parked at once.
 */
public class MessageErrorException extends RuntimeException {

    public MessageErrorException(String message, Throwable cause) {
        super(message, cause);
    }
}
