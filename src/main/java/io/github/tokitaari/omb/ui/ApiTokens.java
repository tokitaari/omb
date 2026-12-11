package io.github.tokitaari.omb.ui;

import java.util.List;
import java.util.Map;

import org.springframework.core.convert.converter.Converter;
import org.springframework.security.authentication.AbstractAuthenticationToken;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

/**
 * Bearer tokens (JWT) from the identity provider for scripts and CI, e.g. from the client credentials flow of a
 * Keycloak service account or an Entra ID app registration. The token's roles or groups are mapped like those of
 * a web UI login ({@code omb.ui.oidc.*}); the user name is the client, so the audit log shows who made a change.
 */
public class ApiTokens implements Converter<Jwt, AbstractAuthenticationToken> {

    /** Claims naming the caller, in order: Keycloak, Entra ID v2, OAuth2 token exchange, Entra ID v1, subject. */
    private static final List<String> NAME_CLAIMS = List.of("preferred_username", "azp", "client_id", "appid", "sub");

    private final OidcRoleMapper roleMapper;

    public ApiTokens(OidcRoleMapper roleMapper) {
        this.roleMapper = roleMapper;
    }

    @Override
    public AbstractAuthenticationToken convert(Jwt jwt) {
        return new JwtAuthenticationToken(jwt, roleMapper.map(jwt.getClaims()), name(jwt.getClaims()));
    }

    static String name(Map<String, Object> claims) {
        return NAME_CLAIMS.stream().map(claims::get).filter(v -> v instanceof String s && !s.isBlank())
                .map(String.class::cast).findFirst().orElse("unknown");
    }

    /**
     * Without an audience check the bridge would accept every token of the identity provider, including those
     * issued for other applications.
     */
    public static void checkAudiences(String issuerUri, List<String> audiences) {
        if (issuerUri != null && !issuerUri.isBlank() && (audiences == null || audiences.isEmpty())) {
            throw new IllegalStateException("spring.security.oauth2.resourceserver.jwt.audiences is required with an"
                    + " issuer-uri: name the audience of tokens meant for the bridge (e.g. api://omb), so tokens the"
                    + " identity provider issued for other applications are refused");
        }
    }
}
