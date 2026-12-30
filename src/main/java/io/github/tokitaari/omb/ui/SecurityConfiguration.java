package io.github.tokitaari.omb.ui;

import java.util.List;
import java.util.Set;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.hierarchicalroles.RoleHierarchy;
import org.springframework.security.access.hierarchicalroles.RoleHierarchyImpl;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.GrantedAuthority;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserRequest;
import org.springframework.security.oauth2.client.oidc.userinfo.OidcUserService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.client.userinfo.OAuth2UserService;
import org.springframework.security.oauth2.core.oidc.user.DefaultOidcUser;
import org.springframework.security.oauth2.core.oidc.user.OidcUser;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.HttpStatusEntryPoint;
import org.springframework.security.web.authentication.LoginUrlAuthenticationEntryPoint;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;
import org.springframework.security.web.access.intercept.AuthorizationFilter;
import org.springframework.security.web.header.writers.ReferrerPolicyHeaderWriter.ReferrerPolicy;
import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
import org.springframework.security.web.util.matcher.RequestHeaderRequestMatcher;

/**
 * Web UI security: login with local users and, if a provider is configured under
 * {@code spring.security.oauth2.client}, with OIDC. Probes and metrics stay open, because
 * Kubernetes and Prometheus call them without a login.
 */
@Configuration(proxyBeanMethods = false)
public class SecurityConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(SecurityConfiguration.class);

    static final String CONTENT_SECURITY_POLICY = "default-src 'self'; script-src 'self'; style-src 'self';"
            + " img-src 'self' data:; font-src 'self'; connect-src 'self'; object-src 'none'; base-uri 'self';"
            + " form-action 'self'; frame-ancestors 'none'";

    @Bean
    SecurityFilterChain securityFilterChain(HttpSecurity http, ObjectProvider<ClientRegistrationRepository> oidc,
            ObjectProvider<JwtDecoder> jwtDecoder, OidcRoleMapper roleMapper,
            Environment environment, LoginThrottle loginThrottle, LocalUsers localUsers, ExternalLogins externalLogins) throws Exception {
        http.authorizeHttpRequests(requests -> requests
                        .requestMatchers("/actuator/health", "/actuator/health/**", "/actuator/info",
                                "/actuator/prometheus").permitAll()
                        // The login page shows the branding, so its files are open too.
                        .requestMatchers("/login", "/error", "/css/**", "/js/**", "/webjars/**", "/branding/**",
                                "/favicon.svg").permitAll()
                        .requestMatchers("/actuator/**", "/audit", "/api/config", "/api/config/**",
                                "/config", "/config/**", "/users", "/users/**")
                        .hasRole(Role.ADMIN.name())
                        .requestMatchers("/routes/*/dead-letters", "/routes/*/dead-letters/**",
                                "/history", "/history/**")
                        .hasRole(Role.OPERATOR.name())
                        .requestMatchers(HttpMethod.POST, "/routes/**").hasRole(Role.OPERATOR.name())
                        .anyRequest().hasRole(Role.VIEWER.name()))
                .formLogin(form -> form.loginPage("/login").permitAll())
                // Here a browser never sends an Authorization header itself (the API gives 401 without
                // a Basic challenge). Thus requests with this header are not cross-site forgeries.
                .csrf(csrf -> csrf.ignoringRequestMatchers(
                        request -> request.getHeader(HttpHeaders.AUTHORIZATION) != null))
                .logout(logout -> logout.logoutSuccessUrl("/login?logout"))
                // Locked logins stop before the password is checked.
                .addFilterBefore(new LoginThrottleFilter(loginThrottle), UsernamePasswordAuthenticationFilter.class)
                // After a change of a local user in the web UI, its sessions end.
                .addFilterBefore(new ChangedUserFilter(localUsers), AuthorizationFilter.class)
                .headers(headers -> headers
                        // Only the bridge's own scripts, styles and images; no inline code, no framing.
                        .contentSecurityPolicy(csp -> csp.policyDirectives(CONTENT_SECURITY_POLICY))
                        .referrerPolicy(referrer -> referrer.policy(ReferrerPolicy.SAME_ORIGIN))
                        .permissionsPolicyHeader(permissions -> permissions.policy(
                                "camera=(), microphone=(), geolocation=(), payment=(), usb=()")))
                .exceptionHandling(errors -> errors
                        .defaultAuthenticationEntryPointFor(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED),
                                PathPatternRequestMatcher.withDefaults().matcher("/api/**"))
                        // Background refreshes (htmx) get 401 instead of the login page as content.
                        .defaultAuthenticationEntryPointFor(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED),
                                new RequestHeaderRequestMatcher("HX-Request"))
                        .defaultAuthenticationEntryPointFor(new LoginUrlAuthenticationEntryPoint("/login"),
                                request -> true));
        if (environment.getProperty("omb.api.basic-auth", Boolean.class, true)) {
            // Scripts (CI, GitOps tools) can call the API with HTTP Basic and local users.
            // No Basic challenge, so browsers never ask for Basic credentials and never keep them.
            http.httpBasic(basic -> basic.authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)));
        }
        if (jwtDecoder.getIfAvailable() != null) {
            ApiTokens.checkAudiences(environment.getProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri"),
                    Binder.get(environment).bind("spring.security.oauth2.resourceserver.jwt.audiences",
                            Bindable.listOf(String.class)).orElse(List.of()));
            // Scripts call the API with bearer tokens of the identity provider (client credentials).
            http.oauth2ResourceServer(server -> server
                    .jwt(jwt -> jwt.jwtAuthenticationConverter(new ApiTokens(roleMapper)))
                    .authenticationEntryPoint(new HttpStatusEntryPoint(HttpStatus.UNAUTHORIZED)));
        }
        boolean oidcEnabled = oidc.getIfAvailable() != null;
        if (oidcEnabled) {
            http.oauth2Login(login -> login.loginPage("/login")
                    .userInfoEndpoint(userInfo -> userInfo.oidcUserService(oidcUserService(roleMapper, externalLogins))));
        }
        if (!oidcEnabled && localUsers.isEmpty()) {
            LOG.warn("Web UI: no local users (omb.ui.users) and no OIDC provider configured; nobody can log in.");
        }
        return http.build();
    }

    @Bean
    static RoleHierarchy roleHierarchy() {
        return RoleHierarchyImpl.fromHierarchy(Role.ADMIN.authority() + " > " + Role.OPERATOR.authority() + "\n"
                + Role.OPERATOR.authority() + " > " + Role.VIEWER.authority());
    }

    @Bean
    LocalUsers localUsers(UiProperties properties, JdbcTemplate jdbcTemplate) {
        return new LocalUsers(properties.users(), jdbcTemplate, PasswordEncoderFactories.createDelegatingPasswordEncoder());
    }

    @Bean
    ExternalLogins externalLogins(JdbcTemplate jdbcTemplate) {
        return new ExternalLogins(jdbcTemplate);
    }

    @Bean
    LoginThrottle loginThrottle(UiProperties properties) {
        return new LoginThrottle(properties.login(), java.time.Clock.systemUTC());
    }

    @Bean
    OidcRoleMapper oidcRoleMapper(UiProperties properties) {
        return new OidcRoleMapper(properties.oidc());
    }

    private static OAuth2UserService<OidcUserRequest, OidcUser> oidcUserService(OidcRoleMapper roleMapper,
            ExternalLogins externalLogins) {
        OidcUserService delegate = new OidcUserService();
        return request -> {
            OidcUser user = delegate.loadUser(request);
            Set<GrantedAuthority> roles = roleMapper.map(user.getClaims());
            String nameClaim = user.getClaims().containsKey("preferred_username") ? "preferred_username" : "sub";
            // Also without a role: the page "Users" then shows the groups that the bridge read.
            externalLogins.record(request.getClientRegistration().getRegistrationId(), user.getSubject(),
                    String.valueOf(user.getClaims().get(nameClaim)), roleMapper.values(user.getClaims()),
                    roleMapper.groupsOverage(user.getClaims()));
            return new DefaultOidcUser(roles, user.getIdToken(), user.getUserInfo(), nameClaim);
        };
    }
}
