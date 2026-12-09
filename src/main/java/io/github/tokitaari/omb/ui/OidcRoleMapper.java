package io.github.tokitaari.omb.ui;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/** Turns the roles or groups the identity provider puts into a claim into web UI roles. */
public class OidcRoleMapper {

    private final UiProperties.Oidc settings;

    public OidcRoleMapper(UiProperties.Oidc settings) {
        this.settings = settings;
    }

    public Set<GrantedAuthority> map(Map<String, Object> claims) {
        Set<GrantedAuthority> authorities = new LinkedHashSet<>();
        for (String value : values(claims)) {
            Role role = value.equals(settings.adminRole()) ? Role.ADMIN
                    : value.equals(settings.operatorRole()) ? Role.OPERATOR
                    : value.equals(settings.viewerRole()) ? Role.VIEWER
                    : null;
            if (role != null) {
                authorities.add(new SimpleGrantedAuthority(role.authority()));
            }
        }
        return authorities;
    }

    private List<String> values(Map<String, Object> claims) {
        Object current = claims;
        for (String part : settings.rolesClaim().split("\\.")) {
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
