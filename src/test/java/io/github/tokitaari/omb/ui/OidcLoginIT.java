package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.CookieHandler;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Login through a real OIDC provider (Keycloak). Roles come from the provider. The bridge refuses
 * users without a bridge role. The login page shows the provider. The bridge reads roles and groups
 * from two claims. Keycloak sends groups as full paths. See docs/testing/test-catalog.md (T-48, T-128).
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "omb.routes[0].id=oidc-route",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.oidc.in",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.oidc.out",
        "spring.security.oauth2.client.registration.keycloak.client-id=omb-ui",
        "spring.security.oauth2.client.registration.keycloak.client-secret=omb-ui-secret",
        "spring.security.oauth2.client.registration.keycloak.client-name=Keycloak",
        "spring.security.oauth2.client.registration.keycloak.scope=openid,profile",
        "omb.ui.oidc.roles-claims[0]=roles",
        "omb.ui.oidc.roles-claims[1]=groups",
        "omb.ui.oidc.operator-roles[0]=omb-operator",
        "omb.ui.oidc.operator-roles[1]=/IT/omb-operators"
})
@DirtiesContext
class OidcLoginIT {

    static final GenericContainer<?> KEYCLOAK =
            new GenericContainer<>(DockerImageName.parse("mirror.gcr.io/keycloak/keycloak:26.4"))
                    .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "admin")
                    .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", "admin")
                    .withCopyFileToContainer(MountableFile.forClasspathResource("keycloak/omb-realm.json"),
                            "/opt/keycloak/data/import/omb-realm.json")
                    .withCommand("start-dev", "--import-realm")
                    .withExposedPorts(8080)
                    .waitingFor(Wait.forHttp("/realms/omb/.well-known/openid-configuration")
                            .withStartupTimeout(Duration.ofMinutes(3)));

    static {
        KEYCLOAK.start();
    }

    @LocalServerPort
    int port;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
        registry.add("spring.security.oauth2.client.provider.keycloak.issuer-uri",
                () -> "http://localhost:" + KEYCLOAK.getMappedPort(8080) + "/realms/omb");
    }

    @Test
    void loginPageOffersTheProvider() throws Exception {
        HttpResponse<String> login = browser().send(get("/login"), HttpResponse.BodyHandlers.ofString());
        assertThat(login.body()).contains("Log in with Keycloak", "/oauth2/authorization/keycloak");
    }

    @Test
    void userWithOperatorRoleInTheProviderCanOperate() throws Exception {
        HttpClient browser = browser();
        HttpResponse<String> page = logIn(browser, "kate", "kate-pass");

        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("kate", "operator", "oidc-route", "Stop");
    }

    @Test
    void userWithoutBridgeRoleIsRefused() throws Exception {
        HttpResponse<String> page = logIn(browser(), "nora", "nora-pass");

        assertThat(page.statusCode()).isEqualTo(403);
    }

    /** T-128 */
    @Test
    void userInAConfiguredGroupCanOperate() throws Exception {
        HttpResponse<String> page = logIn(browser(), "gus", "gus-pass");

        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains("gus", "operator", "oidc-route", "Stop");
    }

    /** T-128 */
    @Test
    void userInAGroupOfTheSameNameElsewhereIsRefused() throws Exception {
        HttpResponse<String> page = logIn(browser(), "pat", "pat-pass");

        assertThat(page.statusCode()).isEqualTo(403);
    }

    private HttpResponse<String> logIn(HttpClient browser, String user, String password) throws Exception {
        HttpResponse<String> form = browser.send(get("/oauth2/authorization/keycloak"),
                HttpResponse.BodyHandlers.ofString());
        Matcher action = Pattern.compile("id=\"kc-form-login\"[^>]*action=\"([^\"]+)\"").matcher(form.body());
        assertThat(action.find()).as("Keycloak login form").isTrue();
        String body = "username=" + enc(user) + "&password=" + enc(password) + "&credentialId=";
        HttpResponse<String> result = browser.send(HttpRequest.newBuilder(URI.create(action.group(1).replace("&amp;", "&")))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
        return result;
    }

    private HttpClient browser() {
        return HttpClient.newBuilder().cookieHandler(new SimpleCookieJar())
                .followRedirects(HttpClient.Redirect.NORMAL).build();
    }

    private HttpRequest get(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
    }

    /**
     * Keycloak marks its cookies {@code Secure}, which browsers still send to http://localhost but
     * java.net.CookieManager does not; this jar keeps all cookies per host.
     */
    private static final class SimpleCookieJar extends CookieHandler {

        private final java.util.Map<String, java.util.Map<String, String>> cookies = new java.util.HashMap<>();

        @Override
        public java.util.Map<String, java.util.List<String>> get(URI uri,
                java.util.Map<String, java.util.List<String>> headers) {
            java.util.Map<String, String> forHost = cookies.getOrDefault(uri.getHost(), java.util.Map.of());
            if (forHost.isEmpty()) {
                return java.util.Map.of();
            }
            String header = forHost.entrySet().stream().map(e -> e.getKey() + "=" + e.getValue())
                    .collect(java.util.stream.Collectors.joining("; "));
            return java.util.Map.of("Cookie", java.util.List.of(header));
        }

        @Override
        public void put(URI uri, java.util.Map<String, java.util.List<String>> headers) {
            headers.forEach((name, values) -> {
                if (name != null && name.equalsIgnoreCase("Set-Cookie")) {
                    for (String value : values) {
                        String pair = value.split(";", 2)[0];
                        int eq = pair.indexOf('=');
                        java.util.Map<String, String> forHost =
                                cookies.computeIfAbsent(uri.getHost(), h -> new java.util.LinkedHashMap<>());
                        if (value.toLowerCase().contains("max-age=0")) {
                            forHost.remove(pair.substring(0, eq).trim());
                        } else {
                            forHost.put(pair.substring(0, eq).trim(), pair.substring(eq + 1).trim());
                        }
                    }
                }
            });
        }
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
