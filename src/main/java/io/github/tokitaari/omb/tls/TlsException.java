package io.github.tokitaari.omb.tls;

/** TLS settings that cannot be used, e.g. a missing file or a wrong password; the message names the setting. */
public class TlsException extends IllegalStateException {

    public TlsException(String message, Throwable cause) {
        super(message, cause);
    }

    public TlsException(String message) {
        super(message);
    }
}
