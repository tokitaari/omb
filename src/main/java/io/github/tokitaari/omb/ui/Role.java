package io.github.tokitaari.omb.ui;

/**
 * Web UI roles; each includes the ones below it.
 * VIEWER sees routes and connections. OPERATOR also stops and starts routes and handles dead letters.
 * ADMIN also changes the configuration and the users, and reads the audit log.
 */
public enum Role {
    VIEWER, OPERATOR, ADMIN;

    /** The Spring Security authority of the role, for example {@code ROLE_ADMIN}. */
    public String authority() {
        return "ROLE_" + name();
    }
}
