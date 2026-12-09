package io.github.tokitaari.omb.configstore;

/** The configuration cannot be changed at runtime. */
public class ConfigReadOnlyException extends RuntimeException {

    public ConfigReadOnlyException(String message) {
        super(message);
    }
}
