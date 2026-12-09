package io.github.tokitaari.omb.ui;

/**
 * Web UI roles; each includes the ones below it.
 * VIEWER sees routes and connections, OPERATOR also stops and starts routes and handles dead
 * letters, ADMIN also reads the audit log.
 */
public enum Role {
    VIEWER, OPERATOR, ADMIN;

    public String authority() {
        return "ROLE_" + name();
    }
}
