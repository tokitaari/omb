package io.github.tokitaari.omb;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.Map;

import com.jayway.jsonpath.JsonPath;
import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

/**
 * Endpoints that Kubernetes and monitoring use. Liveness must not depend on brokers, because a
 * broker outage must not restart the pod. Readiness must depend on them. Prometheus metrics count
 * messages for each route. See docs/testing/test-catalog.md (T-23, T-24).
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        // This test reads the health components; by default only admins see them (T-149).
        "management.endpoint.health.show-details=always",
        "omb.routes[0].id=obs",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.obs",
        "omb.routes[0].target.type=ibmmq",
        "omb.routes[0].target.queue=DEV.OMB.OBS"
})
@DirtiesContext
class ObservabilityIT {

    private static BrokerClient brokers;

    @LocalManagementPort
    int managementPort;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.obs");
        brokers.drainMq("DEV.OMB.OBS");
    }

    @AfterAll
    static void cleanUp() {
        brokers.deleteRabbitQueue("omb.obs");
        brokers.close();
    }

    @Test
    void livenessIgnoresBrokersAndReadinessChecksThem() {
        String liveness = get("/actuator/health/liveness");
        String readiness = get("/actuator/health/readiness");

        assertThat(JsonPath.<String>read(liveness, "$.status")).isEqualTo("UP");
        assertThat(JsonPath.<Map<String, Object>>read(liveness, "$.components")).doesNotContainKeys("rabbit", "jms", "db");
        assertThat(JsonPath.<String>read(readiness, "$.status")).isEqualTo("UP");
        assertThat(JsonPath.<Map<String, Object>>read(readiness, "$.components")).containsKeys("rabbit", "jms", "db");
    }

    @Test
    void prometheusCountsDeliveredMessagesPerRoute() {
        brokers.publishBytesToRabbit("omb.obs", "count me", null);
        assertThat(brokers.receiveFromMq("DEV.OMB.OBS", 1, 10_000)).containsExactly("count me");

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(get("/actuator/prometheus"))
                        .containsPattern("camel_exchanges_succeeded_total\\{[^}]*routeId=\"obs\"[^}]*\\} 1\\.0")
                        .contains("jvm_memory_used_bytes"));
    }

    private String get(String path) {
        return RestClient.create("http://localhost:" + managementPort).get().uri(path)
                .retrieve().body(String.class);
    }
}
