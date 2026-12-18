package io.github.tokitaari.omb.bridge;

/**
 * A failure that the message itself causes. Examples are a transform that the bridge cannot apply to
 * the body, and a file name that SMB refuses. Retries cannot help, so the bridge parks the message
 * immediately.
 */
public class MessageErrorException extends RuntimeException {

    public MessageErrorException(String message, Throwable cause) {
        super(message, cause);
    }
}
