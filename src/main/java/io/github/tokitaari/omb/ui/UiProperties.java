package io.github.tokitaari.omb.ui;

import java.util.List;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Web UI login settings under {@code omb.ui}.
 *
 * @param users local users, e.g. from a Kubernetes Secret; passwords as hashes with prefix,
 *              such as {@code {bcrypt}$2a$10$...}
 * @param oidc  how roles are read from the identity provider; the provider itself is configured
 *              with the standard {@code spring.security.oauth2.client.*} properties
 */
@ConfigurationProperties(prefix = "omb.ui")
public record UiProperties(List<LocalUser> users, Oidc oidc) {

    public UiProperties {
        users = users == null ? List.of() : List.copyOf(users);
        oidc = oidc == null ? new Oidc(null, null, null, null) : oidc;
        if (users.stream().map(LocalUser::username).distinct().count() != users.size()) {
            throw new IllegalArgumentException("omb.ui.users contains a username twice");
        }
    }

    /** A local user; {@code password} must name its encoding, e.g. {@code {bcrypt}...}. */
    public record LocalUser(String username, String password, Set<Role> roles) {

        public LocalUser {
            if (username == null || username.isBlank()) {
                throw new IllegalArgumentException("omb.ui.users: username is required");
            }
            if (password == null || !password.matches("\\{[a-zA-Z0-9_-]+}.+")) {
                throw new IllegalArgumentException("omb.ui.users: password of " + username
                        + " must be a hash with encoding prefix, e.g. {bcrypt}$2a$10$...");
            }
            if (roles == null || roles.isEmpty()) {
                throw new IllegalArgumentException("omb.ui.users: " + username + " needs at least one role");
            }
            roles = Set.copyOf(roles);
        }

        @Override
        public String toString() {
            // Never print the password hash.
            return "LocalUser[" + username + ", " + roles + "]";
        }
    }

    /**
     * @param rolesClaim   claim holding the user's roles or groups; dots descend into nested
     *                     claims (Keycloak: {@code realm_access.roles}); default {@code roles}
     * @param viewerRole   identity-provider role or group for {@link Role#VIEWER}; default {@code omb-viewer}
     * @param operatorRole for {@link Role#OPERATOR}; default {@code omb-operator}
     * @param adminRole    for {@link Role#ADMIN}; default {@code omb-admin}
     */
    public record Oidc(String rolesClaim, String viewerRole, String operatorRole, String adminRole) {

        public Oidc {
            rolesClaim = blankToDefault(rolesClaim, "roles");
            viewerRole = blankToDefault(viewerRole, "omb-viewer");
            operatorRole = blankToDefault(operatorRole, "omb-operator");
            adminRole = blankToDefault(adminRole, "omb-admin");
        }

        private static String blankToDefault(String value, String fallback) {
            return value == null || value.isBlank() ? fallback : value;
        }
    }
}
