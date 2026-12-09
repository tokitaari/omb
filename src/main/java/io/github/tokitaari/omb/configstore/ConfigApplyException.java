package io.github.tokitaari.omb.configstore;

/** A new configuration could not be put into operation; the previous one is active again. */
public class ConfigApplyException extends RuntimeException {

    public ConfigApplyException(String message, Throwable cause) {
        super(message, cause);
    }
}
