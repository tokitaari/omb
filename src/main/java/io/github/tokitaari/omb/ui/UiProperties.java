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
 * @param login brute-force protection of local users
 * @param hideDeadLetterContent the dead-letter page shows failure details and headers but not the message
 *              content, e.g. when messages hold personal data; default false
 */
@ConfigurationProperties(prefix = "omb.ui")
public record UiProperties(List<LocalUser> users, Oidc oidc, Login login, boolean hideDeadLetterContent) {

    public UiProperties {
        users = users == null ? List.of() : List.copyOf(users);
        oidc = oidc == null ? new Oidc(null, null, null, null) : oidc;
        login = login == null ? new Login(null, null, null) : login;
        if (users.stream().map(LocalUser::username).distinct().count() != users.size()) {
            throw new IllegalArgumentException("omb.ui.users contains a username twice");
        }
    }

    /** A local user; {@code password} must be a slow hash naming its encoding, e.g. {@code {bcrypt}...}. */
    public record LocalUser(String username, String password, Set<Role> roles) {

        public LocalUser {
            if (username == null || username.isBlank()) {
                throw new IllegalArgumentException("omb.ui.users: username is required");
            }
            // Slow hashes only: {noop} would keep the password in plain text, SHA and MD5 are guessed quickly.
            if (password == null || !password.matches("\\{(bcrypt|argon2|pbkdf2|scrypt)(@SpringSecurity_v5_8)?}.+")) {
                throw new IllegalArgumentException("omb.ui.users: password of " + username
                        + " must be a bcrypt, argon2, pbkdf2 or scrypt hash with its prefix, e.g. {bcrypt}$2a$10$..."
                        + " (create one with htpasswd -bnBC 10 \"\" <password> | tr -d ':\\n')");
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

    /**
     * @param maxFailures        failed logins of one user name from one client address before both are
     *                           locked; default 5
     * @param maxAddressFailures failed logins from one client address, any user name, before the address
     *                           is locked; default 20
     * @param lockDuration       how long a lock lasts and how long failures are remembered; default 15 minutes
     */
    public record Login(Integer maxFailures, Integer maxAddressFailures, java.time.Duration lockDuration) {

        public Login {
            maxFailures = maxFailures == null ? 5 : maxFailures;
            maxAddressFailures = maxAddressFailures == null ? 20 : maxAddressFailures;
            lockDuration = lockDuration == null ? java.time.Duration.ofMinutes(15) : lockDuration;
            if (maxFailures < 1 || maxAddressFailures < 1 || lockDuration.isNegative() || lockDuration.isZero()) {
                throw new IllegalArgumentException("omb.ui.login: max-failures, max-address-failures and"
                        + " lock-duration must be positive");
            }
        }
    }
}
