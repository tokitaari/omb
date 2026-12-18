package io.github.tokitaari.omb.configstore;

/** The bridge was not able to put a new configuration into operation. The previous configuration is active again. */
public class ConfigApplyException extends RuntimeException {

    public ConfigApplyException(String message, Throwable cause) {
        super(message, cause);
    }
}
