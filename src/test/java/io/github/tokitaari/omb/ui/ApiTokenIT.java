package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;

import com.jayway.jsonpath.JsonPath;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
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
 * Scripts call the API with bearer tokens (JWT) from the identity provider, here the client
 * credentials flow of Keycloak. Roles come from the token. The bridge refuses tokens for other
 * applications. You can switch off HTTP Basic. See docs/testing/test-catalog.md (T-130).
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "omb.routes[0].id=api-route",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.api.in",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.api.out",
        "spring.security.oauth2.resourceserver.jwt.audiences=omb-api",
        "omb.api.basic-auth=false",
        "omb.ui.users[0].username=ada",
        "omb.ui.users[0].password={bcrypt}$2a$10$UyD50JuzKjFHDOewex2QnOmRMbLQP40iVGISwlMPBRAe8KRsfzVrC",
        "omb.ui.users[0].roles=admin"
})
@DirtiesContext
class ApiTokenIT {

    static final GenericContainer<?> KEYCLOAK =
            new GenericContainer<>(DockerImageName.parse("mirror.gcr.io/keycloak/keycloak:26.4"))
                    .withEnv("KC_BOOTSTRAP_ADMIN_USERNAME", "admin")
                    .withEnv("KC_BOOTSTRAP_ADMIN_PASSWORD", "admin")
                    .withCopyFileToContainer(MountableFile.forClasspathResource("keycloak/omb-api-realm.json"),
                            "/opt/keycloak/data/import/omb-api-realm.json")
                    .withCommand("start-dev", "--import-realm")
                    .withExposedPorts(8080)
                    .waitingFor(Wait.forHttp("/realms/omb-api/.well-known/openid-configuration")
                            .withStartupTimeout(Duration.ofMinutes(3)));

    static {
        KEYCLOAK.start();
    }

    private final HttpClient http = HttpClient.newHttpClient();

    @LocalServerPort
    int port;

    @Autowired
    AuditLog auditLog;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
        registry.add("spring.security.oauth2.resourceserver.jwt.issuer-uri", ApiTokenIT::issuer);
    }

    private static String issuer() {
        return "http://localhost:" + KEYCLOAK.getMappedPort(8080) + "/realms/omb-api";
    }

    @Test
    void anAdminTokenReadsAndValidatesTheConfigurationWithoutCsrfToken() throws Exception {
        String token = token("omb-deploy", "deploy-secret");

        HttpResponse<String> config = send(bearer("/api/config", token).GET());
        assertThat(config.statusCode()).isEqualTo(200);
        assertThat(config.body()).contains("id: api-route");

        HttpResponse<String> validate = send(bearer("/api/config/validate", token)
                .header("Content-Type", "application/yaml")
                .POST(HttpRequest.BodyPublishers.ofString("omb: {routes: []}")));
        assertThat(validate.statusCode()).isEqualTo(200);
        assertThat(JsonPath.<Boolean>read(validate.body(), "$.valid")).isTrue();
    }

    @Test
    void changesMadeWithATokenNameTheClientInTheAuditLogAndRequestsAreNotLoggedAsLogins() throws Exception {
        String token = token("omb-deploy", "deploy-secret");

        assertThat(send(bearer("/routes/api-route/stop", token).POST(HttpRequest.BodyPublishers.noBody()))
                .statusCode()).isLessThan(400);
        assertThat(send(bearer("/routes/api-route/start", token).POST(HttpRequest.BodyPublishers.noBody()))
                .statusCode()).isLessThan(400);

        assertThat(auditLog.recent(50)).anySatisfy(entry -> {
            assertThat(entry.username()).isEqualTo("service-account-omb-deploy");
            assertThat(entry.action()).isEqualTo("route.stop");
        });
        assertThat(auditLog.recent(50)).noneSatisfy(entry -> {
            assertThat(entry.username()).isEqualTo("service-account-omb-deploy");
            assertThat(entry.action()).isEqualTo("login");
        });
    }

    @Test
    void aViewerTokenCannotReadTheConfiguration() throws Exception {
        String token = token("omb-monitor", "monitor-secret");

        assertThat(send(bearer("/api/config", token).GET()).statusCode()).isEqualTo(403);
        assertThat(send(bearer("/", token).GET()).statusCode()).isEqualTo(200);
    }

    @Test
    void tokensForOtherApplicationsAndInvalidTokensAreRefusedAndNeverWrittenToTheAuditLog() throws Exception {
        // other-app has the admin role, but its token is meant for "other-api".
        String foreign = token("other-app", "other-secret");
        assertThat(send(bearer("/api/config", foreign).GET()).statusCode()).isEqualTo(401);
        assertThat(send(bearer("/api/config", "not-a-token").GET()).statusCode()).isEqualTo(401);
        assertThat(send(request("/api/config").GET()).statusCode()).isEqualTo(401);

        assertThat(auditLog.recent(50)).anySatisfy(entry -> {
            assertThat(entry.action()).isEqualTo("login");
            assertThat(entry.outcome()).isEqualTo("failed");
            assertThat(entry.username()).isEqualTo("bearer token");
        });
        // One entry per refused token: no second one from the login form's provider manager.
        assertThat(auditLog.recent(50)).noneSatisfy(entry ->
                assertThat(String.valueOf(entry.detail())).contains("No AuthenticationProvider found"));
        assertThat(auditLog.recent(50)).allSatisfy(entry -> {
            assertThat(entry.username()).doesNotContain(foreign.substring(0, 20)).doesNotContain("not-a-token");
            assertThat(String.valueOf(entry.detail())).doesNotContain(foreign.substring(0, 20));
        });
    }

    @Test
    void httpBasicCanBeSwitchedOff() throws Exception {
        String basic = "Basic " + Base64.getEncoder().encodeToString("ada:ada-pass".getBytes(StandardCharsets.UTF_8));
        assertThat(send(request("/api/config").header("Authorization", basic).GET()).statusCode()).isEqualTo(401);
    }

    private String token(String client, String secret) throws Exception {
        String form = "grant_type=client_credentials&client_id=" + enc(client) + "&client_secret=" + enc(secret);
        HttpResponse<String> response = http.send(HttpRequest.newBuilder(
                        URI.create(issuer() + "/protocol/openid-connect/token"))
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)).build(), HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
        return JsonPath.read(response.body(), "$.access_token");
    }

    private HttpRequest.Builder request(String path) {
        return HttpRequest.newBuilder(URI.create("http://localhost:" + port + path));
    }

    private HttpRequest.Builder bearer(String path, String token) {
        return request(path).header("Authorization", "Bearer " + token);
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String enc(String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8);
    }
}
