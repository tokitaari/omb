package io.github.tokitaari.omb.ui;

import java.util.List;
import java.util.Set;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * Web UI login settings under {@code omb.ui}.
 *
 * @param users local users, for example from a Kubernetes Secret; passwords as hashes with prefix,
 *              such as {@code {bcrypt}$2a$10$...}
 * @param oidc  how the bridge reads roles from the identity provider; the standard
 *              {@code spring.security.oauth2.client.*} properties configure the provider itself
 * @param login brute-force protection of local users
 * @param hideDeadLetterContent the dead-letter page shows failure details and headers, but not the
 *              message content, for example when messages contain personal data; default false
 */
@ConfigurationProperties(prefix = "omb.ui")
public record UiProperties(List<LocalUser> users, Oidc oidc, Login login, boolean hideDeadLetterContent) {

    public UiProperties {
        users = users == null ? List.of() : List.copyOf(users);
        oidc = oidc == null ? new Oidc(null, null, null, null) : oidc;
        login = login == null ? new Login(null, null, null) : login;
        if (users.stream().map(user -> user.username().toLowerCase(java.util.Locale.ROOT)).distinct().count() != users.size()) {
            throw new IllegalArgumentException("omb.ui.users contains a username twice (capital and small letters are not different)");
        }
    }

    /** A local user. {@code password} must be a slow hash that names its encoding, for example {@code {bcrypt}...}. */
    public record LocalUser(String username, String password, Set<Role> roles) {

        public LocalUser {
            if (username == null || username.isBlank()) {
                throw new IllegalArgumentException("omb.ui.users: username is required");
            }
            // Slow hashes only: {noop} keeps the password in plain text, and it is easy to guess SHA and MD5.
            if (password == null || !password.matches("\\{(bcrypt|argon2|pbkdf2|scrypt)(@SpringSecurity_v5_8)?}.+")) {
                throw new IllegalArgumentException("omb.ui.users: password of " + username
                        + " must be a bcrypt, argon2, pbkdf2 or scrypt hash with its prefix, for example {bcrypt}$2a$10$..."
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
     * How the bridge reads roles from the identity provider. Several identity-provider roles or groups
     * can give each role. The bridge reads them from one or more claims. The comparison is exact. A
     * configured name without a slash also matches a Keycloak top-level group path ({@code omb-admins}
     * matches {@code /omb-admins}). A sub-group needs its full path ({@code /IT/omb-admins}).
     *
     * @param rolesClaim    claim with the roles or groups of the user; dots go into nested
     *                      claims (Keycloak: {@code realm_access.roles}); default {@code roles}
     * @param rolesClaims   more claims, for example {@code [roles, groups]}; together with {@code rolesClaim}
     * @param viewerRole    identity-provider role or group for {@link Role#VIEWER}; default {@code omb-viewer}
     * @param operatorRole  for {@link Role#OPERATOR}; default {@code omb-operator}
     * @param adminRole     for {@link Role#ADMIN}; default {@code omb-admin}
     * @param viewerRoles   more roles or groups for {@link Role#VIEWER}, for example Entra ID group object ids
     * @param operatorRoles more roles or groups for {@link Role#OPERATOR}
     * @param adminRoles    more roles or groups for {@link Role#ADMIN}
     */
    public record Oidc(String rolesClaim, List<String> rolesClaims, String viewerRole, String operatorRole,
            String adminRole, List<String> viewerRoles, List<String> operatorRoles, List<String> adminRoles) {

        @ConstructorBinding
        public Oidc {
            rolesClaims = clean(rolesClaims);
            viewerRoles = clean(viewerRoles);
            operatorRoles = clean(operatorRoles);
            adminRoles = clean(adminRoles);
            // A default name only applies while nothing is configured for the role.
            rolesClaim = blankToDefault(rolesClaim, rolesClaims.isEmpty() ? "roles" : null);
            viewerRole = blankToDefault(viewerRole, viewerRoles.isEmpty() ? "omb-viewer" : null);
            operatorRole = blankToDefault(operatorRole, operatorRoles.isEmpty() ? "omb-operator" : null);
            adminRole = blankToDefault(adminRole, adminRoles.isEmpty() ? "omb-admin" : null);
        }

        /** Only the single settings, as before the lists existed. */
        public Oidc(String rolesClaim, String viewerRole, String operatorRole, String adminRole) {
            this(rolesClaim, null, viewerRole, operatorRole, adminRole, null, null, null);
        }

        /** The claims to read, each one time. */
        public List<String> claims() {
            return join(rolesClaim, rolesClaims);
        }

        public List<String> viewerValues() {
            return join(viewerRole, viewerRoles);
        }

        public List<String> operatorValues() {
            return join(operatorRole, operatorRoles);
        }

        public List<String> adminValues() {
            return join(adminRole, adminRoles);
        }

        private static List<String> join(String single, List<String> more) {
            java.util.LinkedHashSet<String> all = new java.util.LinkedHashSet<>();
            if (single != null) {
                all.add(single);
            }
            all.addAll(more);
            return List.copyOf(all);
        }

        private static List<String> clean(List<String> values) {
            return values == null ? List.of()
                    : values.stream().filter(v -> v != null && !v.isBlank()).map(String::trim).distinct().toList();
        }

        private static String blankToDefault(String value, String fallback) {
            return value == null || value.isBlank() ? fallback : value.trim();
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
