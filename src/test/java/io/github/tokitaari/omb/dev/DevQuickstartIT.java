package io.github.tokitaari.omb.dev;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.CookieHandler;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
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
 * The local quick start works as documented. The test starts the bridge with
 * {@code config/dev-local.yml} and {@code config/dev-oidc.yml}. It accepts the documented local
 * users and the users of the dev Keycloak realm {@code dev/keycloak/omb-realm.json}, each with the
 * documented role. See docs/testing/test-catalog.md (T-80).
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties =
        "spring.config.import=file:config/dev-local.yml,file:config/dev-oidc.yml")
@DirtiesContext
class DevQuickstartIT {

    static final GenericContainer<?> KEYCLOAK =
            new GenericContainer<>(DockerImageName.parse("mirror.gcr.io/keycloak/keycloak:26.4"))
                    .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "admin")
                    .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", "admin")
                    .withCopyFileToContainer(MountableFile.forHostPath(Path.of("dev/keycloak/omb-realm.json")),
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
        // Same realm as in docker compose, only on a random port instead of 8180.
        registry.add("spring.security.oauth2.client.provider.keycloak.issuer-uri",
                () -> "http://localhost:" + KEYCLOAK.getMappedPort(8080) + "/realms/omb");
    }

    @ParameterizedTest
    @CsvSource({"ada, ada-pass, admin", "otto, otto-pass, operator", "vera, vera-pass, viewer"})
    void documentedLocalUserLogsInWithItsRole(String user, String password, String role) throws Exception {
        HttpResponse<String> page = logInLocally(browser(), user, password);

        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.uri().getPath()).isEqualTo("/");
        assertThat(page.body()).contains(user, "<span class=\"roles\">" + role + "</span>");
    }

    @Test
    void wrongLocalPasswordIsRefused() throws Exception {
        HttpResponse<String> page = logInLocally(browser(), "ada", "wrong");

        assertThat(page.uri().toString()).endsWith("/login?error");
    }

    @Test
    void loginPageOffersKeycloak() throws Exception {
        HttpResponse<String> login = browser().send(get("/login"), HttpResponse.BodyHandlers.ofString());

        assertThat(login.body()).contains("Log in with Keycloak", "/oauth2/authorization/keycloak");
    }

    @ParameterizedTest
    @CsvSource({"kim, kim-pass, admin", "kate, kate-pass, operator", "vic, vic-pass, viewer",
            "gus, gus-pass, operator"})
    void documentedKeycloakUserLogsInWithItsRole(String user, String password, String role) throws Exception {
        HttpResponse<String> page = logInWithKeycloak(browser(), user, password);

        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.body()).contains(user, "<span class=\"roles\">" + role + "</span>");
    }

    @Test
    void keycloakUserWithoutBridgeRoleIsRefused() throws Exception {
        HttpResponse<String> page = logInWithKeycloak(browser(), "nora", "nora-pass");

        assertThat(page.statusCode()).isEqualTo(403);
    }

    @Test
    void keycloakUserInAGroupOfTheSameNameElsewhereIsRefused() throws Exception {
        HttpResponse<String> page = logInWithKeycloak(browser(), "pat", "pat-pass");

        assertThat(page.statusCode()).isEqualTo(403);
    }

    private HttpResponse<String> logInLocally(HttpClient browser, String user, String password) throws Exception {
        HttpResponse<String> form = browser.send(get("/login"), HttpResponse.BodyHandlers.ofString());
        Matcher csrf = Pattern.compile("name=\"_csrf\"[^>]*value=\"([^\"]+)\"").matcher(form.body());
        assertThat(csrf.find()).as("CSRF token on the login page").isTrue();
        String body = "username=" + enc(user) + "&password=" + enc(password) + "&_csrf=" + enc(csrf.group(1));
        return browser.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/login"))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpResponse<String> logInWithKeycloak(HttpClient browser, String user, String password)
            throws Exception {
        HttpResponse<String> form = browser.send(get("/oauth2/authorization/keycloak"),
                HttpResponse.BodyHandlers.ofString());
        Matcher action = Pattern.compile("id=\"kc-form-login\"[^>]*action=\"([^\"]+)\"").matcher(form.body());
        assertThat(action.find()).as("Keycloak login form").isTrue();
        String body = "username=" + enc(user) + "&password=" + enc(password) + "&credentialId=";
        return browser.send(HttpRequest.newBuilder(URI.create(action.group(1).replace("&amp;", "&")))
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private HttpClient browser() {
        return HttpClient.newBuilder().cookieHandler(new CookieJar())
                .followRedirects(HttpClient.Redirect.NORMAL).build();
    }

    private HttpRequest get(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path)).GET().build();
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }

    /** Keeps all cookies per host, including Keycloak's {@code Secure} cookies on http://localhost. */
    private static final class CookieJar extends CookieHandler {

        private final Map<String, Map<String, String>> cookies = new HashMap<>();

        @Override
        public Map<String, List<String>> get(URI uri, Map<String, List<String>> headers) {
            Map<String, String> forHost = cookies.getOrDefault(uri.getHost(), Map.of());
            if (forHost.isEmpty()) {
                return Map.of();
            }
            return Map.of("Cookie", List.of(forHost.entrySet().stream()
                    .map(e -> e.getKey() + "=" + e.getValue()).collect(Collectors.joining("; "))));
        }

        @Override
        public void put(URI uri, Map<String, List<String>> headers) {
            headers.forEach((name, values) -> {
                if (name != null && name.equalsIgnoreCase("Set-Cookie")) {
                    for (String value : values) {
                        String pair = value.split(";", 2)[0];
                        int eq = pair.indexOf('=');
                        Map<String, String> forHost = cookies.computeIfAbsent(uri.getHost(), h -> new LinkedHashMap<>());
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
}
