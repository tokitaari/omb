package io.github.tokitaari.omb;

import static org.assertj.core.api.Assertions.assertThat;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

/**
 * Verifies that {@code /actuator/health} reports overall status and the RabbitMQ and IBM MQ
 * connections. Kubernetes probes will use this endpoint.
 *
 * <p>Setup: application on a random port against the RabbitMQ and IBM MQ containers. Expected:
 * {@code status}, {@code components.rabbit.status} and {@code components.jms.status} are {@code UP},
 * and the JMS provider is IBM MQ. Without login only the overall status is shown, so the
 * management port does not tell strangers which brokers the bridge uses.
 * See docs/testing/test-catalog.md (T-04, T-149).
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class HealthEndpointIT {

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
        registry.add("omb.ui.users[0].username", () -> "hadmin");
        registry.add("omb.ui.users[0].password", () -> "{bcrypt}"
                + new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder().encode("hadmin-pass"));
        registry.add("omb.ui.users[0].roles", () -> "ADMIN");
        registry.add("omb.ui.users[1].username", () -> "hviewer");
        registry.add("omb.ui.users[1].password", () -> "{bcrypt}"
                + new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder().encode("hviewer-pass"));
        registry.add("omb.ui.users[1].roles", () -> "VIEWER");
    }

    @LocalManagementPort
    int managementPort;

    @Test
    void healthReportsRabbitMqAndIbmMqAsUp() {
        String body = RestClient.create("http://localhost:" + managementPort)
                .get().uri("/actuator/health").headers(h -> h.setBasicAuth("hadmin", "hadmin-pass"))
                .retrieve().body(String.class);

        DocumentContext health = JsonPath.parse(body);
        assertThat(health.read("$.status", String.class)).isEqualTo("UP");
        assertThat(health.read("$.components.rabbit.status", String.class)).isEqualTo("UP");
        assertThat(health.read("$.components.jms.status", String.class)).isEqualTo("UP");
        assertThat(health.read("$.components.jms.details.provider", String.class)).contains("IBM MQ");
    }

    @Test
    void withoutAnAdminLoginOnlyTheStatusIsShown() {
        for (String user : new String[] {null, "hviewer"}) {
            String body = RestClient.create("http://localhost:" + managementPort).get().uri("/actuator/health")
                    .headers(h -> {
                        if (user != null) {
                            h.setBasicAuth(user, user + "-pass");
                        }
                    })
                    .retrieve().body(String.class);
            assertThat(JsonPath.parse(body).read("$.status", String.class)).isEqualTo("UP");
            assertThat(body).doesNotContain("components", "rabbit", "jms", "details");
        }
        String readiness = RestClient.create("http://localhost:" + managementPort)
                .get().uri("/actuator/health/readiness").retrieve().body(String.class);
        assertThat(readiness).isEqualTo("{\"status\":\"UP\"}");
    }

    @Test
    void theWebPortServesNoActuatorEndpoints(@org.springframework.boot.test.web.server.LocalServerPort int webPort) {
        assertThat(webPort).isNotEqualTo(managementPort);
        org.springframework.http.HttpStatusCode status = RestClient.create("http://localhost:" + webPort)
                .get().uri("/actuator/health").headers(h -> h.setBasicAuth("hadmin", "hadmin-pass"))
                .exchange((request, response) -> response.getStatusCode());
        assertThat(status.value()).isEqualTo(404);
    }
}
