package io.github.tokitaari.omb.tls;

/** TLS settings that the bridge cannot use, for example a missing file or a wrong password. The message names the setting. */
public class TlsException extends IllegalStateException {

    public TlsException(String message, Throwable cause) {
        super(message, cause);
    }

    public TlsException(String message) {
        super(message);
    }
}
