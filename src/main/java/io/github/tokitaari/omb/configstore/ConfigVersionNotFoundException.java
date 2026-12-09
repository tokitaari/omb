package io.github.tokitaari.omb.configstore;

/** A configuration version does not exist. */
public class ConfigVersionNotFoundException extends RuntimeException {

    public ConfigVersionNotFoundException(String message) {
        super(message);
    }
}
