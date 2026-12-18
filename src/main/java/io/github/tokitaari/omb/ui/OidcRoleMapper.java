package io.github.tokitaari.omb.ui;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/** Turns the roles or groups the identity provider puts into a claim into web UI roles. */
public class OidcRoleMapper {

    private static final Logger LOG = LoggerFactory.getLogger(OidcRoleMapper.class);

    private final UiProperties.Oidc settings;

    public OidcRoleMapper(UiProperties.Oidc settings) {
        this.settings = settings;
    }

    /** The bridge roles for the roles and groups in the claims. */
    public Set<GrantedAuthority> map(Map<String, Object> claims) {
        Set<GrantedAuthority> authorities = new LinkedHashSet<>();
        List<String> values = settings.claims().stream().flatMap(claim -> values(claims, claim).stream()).toList();
        grant(authorities, values, settings.adminValues(), Role.ADMIN);
        grant(authorities, values, settings.operatorValues(), Role.OPERATOR);
        grant(authorities, values, settings.viewerValues(), Role.VIEWER);
        if (groupsOverage(claims)) {
            LOG.warn("The identity provider left out the groups of user {} because there are too many (Entra ID"
                    + " groups overage). The bridge uses only the roles in the token. Let the app registration emit only the"
                    + " groups assigned to the application, or use app roles.", claims.get("sub"));
        }
        return authorities;
    }

    /**
     * Whether Entra ID replaced the {@code groups} claim by a reference ({@code _claim_names}), because
     * the user is in too many groups. This is only important when the bridge reads a {@code groups} claim.
     */
    public boolean groupsOverage(Map<String, Object> claims) {
        boolean readsGroups = settings.claims().stream().anyMatch(c -> c.equals("groups") || c.endsWith(".groups"));
        return readsGroups && claims.get("_claim_names") instanceof Map<?, ?> names && names.containsKey("groups");
    }

    private static void grant(Set<GrantedAuthority> authorities, List<String> values, List<String> configured,
            Role role) {
        if (values.stream().anyMatch(value -> configured.stream().anyMatch(name -> matches(name, value)))) {
            authorities.add(new SimpleGrantedAuthority(role.authority()));
        }
    }

    /**
     * Exact match. A configured name without a slash also matches the Keycloak path of a top-level
     * group with that name, but never a sub-group. Thus {@code /Partners/omb-admins} does not give
     * {@code omb-admins}.
     */
    static boolean matches(String configured, String value) {
        return value.equals(configured) || (!configured.startsWith("/") && value.equals("/" + configured));
    }

    private static List<String> values(Map<String, Object> claims, String claim) {
        Object current = claims;
        for (String part : claim.split("\\.")) {
            if (!(current instanceof Map<?, ?> map)) {
                return List.of();
            }
            current = map.get(part);
        }
        if (current instanceof String single) {
            return List.of(single);
        }
        if (current instanceof Collection<?> many) {
            return many.stream().filter(String.class::isInstance).map(String.class::cast).toList();
        }
        return List.of();
    }
}
