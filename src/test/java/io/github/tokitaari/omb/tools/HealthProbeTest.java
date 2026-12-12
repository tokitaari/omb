package io.github.tokitaari.omb.tools;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The image has no shell or curl, so the Podman health check of the Quadlet unit runs
 * {@code java -cp /app/BOOT-INF/classes io.github.tokitaari.omb.tools.HealthProbe}. It must exit 0
 * only when the health endpoint answers 200. See docs/testing/test-catalog.md (T-178).
 */
class HealthProbeTest {

    private HttpServer server;

    @AfterEach
    void stop() {
        if (server != null) {
            server.stop(0);
        }
    }

    private URI serve(int status, Duration delay) throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/actuator/health/liveness", exchange -> {
            try {
                Thread.sleep(delay.toMillis());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            byte[] body = "{\"status\":\"UP\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/actuator/health/liveness");
    }

    // T-178 The health probe exits 0 only for a healthy bridge
    @Test
    void healthyEndpointGivesZero() throws Exception {
        assertThat(HealthProbe.check(serve(200, Duration.ZERO), Duration.ofSeconds(2))).isZero();
    }

    @Test
    void downEndpointGivesOne() throws Exception {
        assertThat(HealthProbe.check(serve(503, Duration.ZERO), Duration.ofSeconds(2))).isEqualTo(1);
    }

    @Test
    void unreachableEndpointGivesOne() {
        assertThat(HealthProbe.check(URI.create("http://127.0.0.1:1/actuator/health/liveness"), Duration.ofSeconds(2)))
                .isEqualTo(1);
    }

    @Test
    void slowEndpointGivesOneAfterTheTimeout() throws Exception {
        long start = System.nanoTime();
        assertThat(HealthProbe.check(serve(200, Duration.ofSeconds(5)), Duration.ofMillis(500))).isEqualTo(1);
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(3));
    }

    @Test
    void defaultsToTheLivenessGroupOnTheManagementPort() {
        assertThat(HealthProbe.uri(new String[0])).isEqualTo(URI.create("http://127.0.0.1:8081/actuator/health/liveness"));
        assertThat(HealthProbe.uri(new String[] {"http://127.0.0.1:9000/actuator/health/readiness"}))
                .isEqualTo(URI.create("http://127.0.0.1:9000/actuator/health/readiness"));
    }
}
