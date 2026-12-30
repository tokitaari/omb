package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.GrantedAuthority;

/** Maps identity-provider roles or groups to UI roles. See docs/testing/test-catalog.md (T-46, T-124, T-125, T-126). */
class OidcRoleMapperTest {

    private static List<String> map(UiProperties.Oidc oidc, Map<String, Object> claims) {
        return new OidcRoleMapper(oidc).map(claims).stream().map(GrantedAuthority::getAuthority).sorted().toList();
    }

    /** T-343 */
    @Test
    void theTestOfGroupsGivesTheSameRoleAsTheLogin() {
        UiProperties.Oidc oidc = new UiProperties.Oidc(null, List.of("roles", "groups"), null, null, null,
                List.of("readers"), List.of("ops", "/IT/ops"), null);
        OidcRoleMapper mapper = new OidcRoleMapper(oidc);
        for (List<String> groups : List.of(List.of("readers"), List.of("readers", "ops"), List.of("/ops"), List.of("/IT/ops"),
                List.of("/HR/ops"), List.of("OPS"), List.of("omb-admin", "readers"), List.<String>of())) {
            List<String> login = map(oidc, Map.of("groups", groups));
            Role highest = mapper.role(groups);
            assertThat(login.contains("ROLE_ADMIN") ? Role.ADMIN : login.contains("ROLE_OPERATOR") ? Role.OPERATOR
                    : login.contains("ROLE_VIEWER") ? Role.VIEWER : null).as(groups.toString()).isEqualTo(highest);
        }
        assertThat(mapper.role(List.of("omb-admin", "readers"))).isEqualTo(Role.ADMIN);
        assertThat(mapper.role("/HR/ops")).isNull();
        assertThat(mapper.values(Map.of("roles", List.of("a", "b"), "groups", List.of("b", "c"), "other", "x")))
                .containsExactly("a", "b", "c");
        assertThat(mapper.configured(Role.OPERATOR)).containsExactly("ops", "/IT/ops");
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

    /** T-124 */
    @Test
    void readsSeveralClaimsAndSeveralGroupsPerRole() {
        UiProperties.Oidc oidc = new UiProperties.Oidc(null, List.of("roles", "groups"), null, null, null,
                List.of("0b1c-viewers"), List.of("OMB Operators", "CN=OMB-Ops,OU=Groups,DC=corp,DC=example"),
                List.of("4f2a-admins"));
        // Viewer from the "roles" claim, operator from the "groups" claim.
        assertThat(map(oidc, Map.of("roles", List.of("0b1c-viewers"), "groups", List.of("OMB Operators"))))
                .containsExactly("ROLE_OPERATOR", "ROLE_VIEWER");
        // Configured lists replace the default names.
        assertThat(map(oidc, Map.of("roles", List.of("omb-viewer", "omb-operator", "omb-admin")))).isEmpty();
        // A distinguished name with commas is one value, not three.
        assertThat(map(oidc, Map.of("groups", List.of("CN=OMB-Ops,OU=Groups,DC=corp,DC=example"))))
                .containsExactly("ROLE_OPERATOR");
        assertThat(map(oidc, Map.of("groups", List.of("4f2a-admins", "0b1c-viewers"))))
                .containsExactly("ROLE_ADMIN", "ROLE_VIEWER");
        // Exact match only: no case folding, no partial names.
        assertThat(map(oidc, Map.of("groups", List.of("omb operators", "4f2a-admins-old", "CN=OMB-Ops")))).isEmpty();
        // The single settings still work together with the lists. A claim that is named twice counts one time.
        UiProperties.Oidc both = new UiProperties.Oidc("groups", List.of("groups"), null, null, "omb-admin", null, null,
                List.of("Admins"));
        assertThat(map(both, Map.of("groups", List.of("Admins")))).containsExactly("ROLE_ADMIN");
        assertThat(both.claims()).containsExactly("groups");
        assertThat(both.adminValues()).containsExactly("omb-admin", "Admins");
    }

    /** T-125 */
    @Test
    void matchesKeycloakGroupPathsSafely() {
        UiProperties.Oidc oidc = new UiProperties.Oidc("groups", null, null, null, null,
                List.of("omb-viewers"), List.of("/IT/omb-operators"), List.of("omb-admins"));
        // Keycloak sends full paths: a top-level group "/omb-viewers" matches the name "omb-viewers".
        assertThat(map(oidc, Map.of("groups", List.of("/omb-viewers")))).containsExactly("ROLE_VIEWER");
        // A sub-group needs its full path ...
        assertThat(map(oidc, Map.of("groups", List.of("/IT/omb-operators")))).containsExactly("ROLE_OPERATOR");
        assertThat(map(oidc, Map.of("groups", List.of("omb-operators")))).isEmpty();
        // ... and a group of the same name elsewhere in the tree is not the configured one.
        assertThat(map(oidc, Map.of("groups", List.of("/Partners/omb-admins", "/IT/omb-viewers")))).isEmpty();
    }

    /** T-126 */
    @Test
    void recognizesTheEntraIdGroupsOverage() {
        OidcRoleMapper mapper = new OidcRoleMapper(new UiProperties.Oidc("groups", null, null, null, null, null, null,
                null));
        assertThat(mapper.groupsOverage(Map.of("_claim_names", Map.of("groups", "src1")))).isTrue();
        assertThat(mapper.groupsOverage(Map.of("groups", List.of("a")))).isFalse();
        assertThat(mapper.groupsOverage(Map.of("_claim_names", "broken"))).isFalse();
        // Only relevant when groups are read at all.
        assertThat(new OidcRoleMapper(new UiProperties.Oidc(null, null, null, null)).groupsOverage(
                Map.of("_claim_names", Map.of("groups", "src1")))).isFalse();
    }
}
