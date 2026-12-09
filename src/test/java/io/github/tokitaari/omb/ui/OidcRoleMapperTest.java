package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;

/** Maps identity-provider roles or groups to UI roles. See docs/testing/test-catalog.md (T-46). */
class OidcRoleMapperTest {

    private static List<String> map(UiProperties.Oidc oidc, Map<String, Object> claims) {
        return new OidcRoleMapper(oidc).map(claims).stream().map(GrantedAuthority::getAuthority).sorted().toList();
    }

    @Test
    void mapsDefaultRoleNamesFromTopLevelClaim() {
        UiProperties.Oidc oidc = new UiProperties.Oidc(null, null, null, null);
        assertThat(map(oidc, Map.of("roles", List.of("omb-operator", "something-else"))))
                .containsExactly("ROLE_OPERATOR");
        assertThat(map(oidc, Map.of("roles", List.of("omb-viewer", "omb-admin"))))
                .containsExactly("ROLE_ADMIN", "ROLE_VIEWER");
    }

    @Test
    void followsNestedClaimPathAsUsedByKeycloak() {
        UiProperties.Oidc oidc = new UiProperties.Oidc("realm_access.roles", null, null, null);
        assertThat(map(oidc, Map.of("realm_access", Map.of("roles", List.of("omb-viewer")))))
                .containsExactly("ROLE_VIEWER");
    }

    @Test
    void usesConfiguredGroupNamesAndAcceptsASingleString() {
        UiProperties.Oidc oidc = new UiProperties.Oidc("groups", "OMB-Read", "OMB-Ops", "OMB-Admins");
        assertThat(map(oidc, Map.of("groups", "OMB-Ops"))).containsExactly("ROLE_OPERATOR");
        assertThat(map(oidc, Map.of("groups", List.of("omb-operator")))).isEmpty();
    }

    @Test
    void missingOrMalformedClaimsGiveNoRoles() {
        UiProperties.Oidc oidc = new UiProperties.Oidc("realm_access.roles", null, null, null);
        assertThat(map(oidc, Map.of())).isEmpty();
        assertThat(map(oidc, Map.of("realm_access", "not a map"))).isEmpty();
        assertThat(map(oidc, Map.of("realm_access", Map.of("roles", 42)))).isEmpty();
    }
}
