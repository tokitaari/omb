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
 * and the JMS provider is IBM MQ. See docs/testing/test-catalog.md (T-04).
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT)
class HealthEndpointIT {

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @LocalManagementPort
    int managementPort;

    @Test
    void healthReportsRabbitMqAndIbmMqAsUp() {
        String body = RestClient.create("http://localhost:" + managementPort)
                .get().uri("/actuator/health")
                .retrieve().body(String.class);

        DocumentContext health = JsonPath.parse(body);
        assertThat(health.read("$.status", String.class)).isEqualTo("UP");
        assertThat(health.read("$.components.rabbit.status", String.class)).isEqualTo("UP");
        assertThat(health.read("$.components.jms.status", String.class)).isEqualTo("UP");
        assertThat(health.read("$.components.jms.details.provider", String.class)).contains("IBM MQ");
    }
}
