package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.oauth2.jwt.Jwt;

/** Bearer tokens for the API: user name, roles and required audiences. See docs/testing/test-catalog.md (T-129, T-131). */
class ApiTokensTest {

    private static Jwt jwt(Map<String, Object> claims) {
        Jwt.Builder builder = Jwt.withTokenValue("t").header("alg", "RS256").issuedAt(Instant.now())
                .expiresAt(Instant.now().plusSeconds(60));
        claims.forEach(builder::claim);
        return builder.build();
    }

    /** T-129 */
    @Test
    void tokensBecomeUsersWithRolesAndAReadableName() {
        ApiTokens tokens = new ApiTokens(new OidcRoleMapper(new UiProperties.Oidc("realm_access.roles", null, null,
                null)));
        Authentication keycloak = tokens.convert(jwt(Map.of("sub", "1b2c", "azp", "omb-deploy",
                "preferred_username", "service-account-omb-deploy",
                "realm_access", Map.of("roles", List.of("omb-admin", "offline_access")))));
        assertThat(keycloak.getName()).isEqualTo("service-account-omb-deploy");
        assertThat(keycloak.getAuthorities()).extracting(GrantedAuthority::getAuthority).containsExactly("ROLE_ADMIN");

        // Entra ID client credentials: app roles in "roles", the client in "azp" (v2) or "appid" (v1).
        ApiTokens entra = new ApiTokens(new OidcRoleMapper(new UiProperties.Oidc(null, null, null, null)));
        assertThat(entra.convert(jwt(Map.of("sub", "9f8e", "azp", "3c4d-client", "roles", List.of("omb-operator"))))
                .getName()).isEqualTo("3c4d-client");
        assertThat(entra.convert(jwt(Map.of("sub", "9f8e", "appid", "5e6f-client"))).getName()).isEqualTo("5e6f-client");
        assertThat(entra.convert(jwt(Map.of("sub", "9f8e", "client_id", "7a8b"))).getName()).isEqualTo("7a8b");
        Authentication noRole = entra.convert(jwt(Map.of("sub", "9f8e")));
        assertThat(noRole.getName()).isEqualTo("9f8e");
        assertThat(noRole.getAuthorities()).isEmpty();
    }

    /** T-131 */
    @Test
    void anIssuerWithoutAudienceIsRefused() {
        ApiTokens.checkAudiences(null, List.of());
        ApiTokens.checkAudiences("https://idp.example/realms/x", List.of("omb-api"));
        assertThatThrownBy(() -> ApiTokens.checkAudiences("https://idp.example/realms/x", List.of()))
                .hasMessage("spring.security.oauth2.resourceserver.jwt.audiences is required with an issuer-uri."
                        + " Name the audience of the tokens for the bridge (for example api://omb). Then the bridge"
                        + " refuses tokens that the identity provider issued for other applications");
    }
}
