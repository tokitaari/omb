package io.github.tokitaari.omb.tools;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Health check for container runtimes without a shell or curl in the image. An example is the
 * Podman health check of the Quadlet unit on RHEL:
 * {@code java -cp /app/BOOT-INF/classes io.github.tokitaari.omb.tools.HealthProbe [url]}.
 * Exits 0 when the URL gives 200, or 1 if not. The default URL is the liveness group on the
 * management port. The probe uses only the JDK, so it starts without the Spring context.
 */
public final class HealthProbe {

    static final URI DEFAULT = URI.create("http://127.0.0.1:8081/actuator/health/liveness");

    private HealthProbe() {
    }

    /** Checks the URL in the first argument, or the default URL. Exits with 0 or 1. */
    public static void main(String[] args) {
        System.exit(check(uri(args), Duration.ofSeconds(5)));
    }

    static URI uri(String[] args) {
        return args.length > 0 ? URI.create(args[0]) : DEFAULT;
    }

    static int check(URI uri, Duration timeout) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(timeout).build();
        HttpRequest request = HttpRequest.newBuilder(uri).timeout(timeout).GET().build();
        try {
            int status = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
            if (status == 200) {
                return 0;
            }
            System.err.println("health check " + uri + ": HTTP " + status);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            System.err.println("health check " + uri + ": interrupted");
        } catch (Exception e) {
            System.err.println("health check " + uri + ": " + e);
        }
        return 1;
    }
}
