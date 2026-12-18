package io.github.tokitaari.omb.configstore;

import java.util.List;

/** The configuration has errors and was not applied. */
public class ConfigInvalidException extends RuntimeException {

    private final List<String> errors;

    public ConfigInvalidException(List<String> errors) {
        super(String.join("; ", errors));
        this.errors = List.copyOf(errors);
    }

    /** The errors, each with its path. */
    public List<String> errors() {
        return errors;
    }
}
