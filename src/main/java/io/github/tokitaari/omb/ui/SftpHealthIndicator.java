package io.github.tokitaari.omb.ui;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

import io.github.tokitaari.omb.config.SftpConnection;
import io.github.tokitaari.omb.files.SftpFileShare;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

/**
 * Checks that the bridge can sign in to every configured SFTP server. Shown in the web UI and at
 * {@code /actuator/health}; not part of readiness. The web UI asks each 5 s. Many servers block a
 * client with too many logins, so the bridge checks a server again only after 30 s.
 */
public class SftpHealthIndicator implements HealthIndicator {

    static final long KEEP_NANOS = Duration.ofSeconds(30).toNanos();

    private record Result(SftpConnection connection, String error, long time) {
    }

    private final Supplier<Map<String, SftpConnection>> connections;
    private final LongSupplier nanoTime;
    private final Map<String, Result> results = new HashMap<>();

    public SftpHealthIndicator(Supplier<Map<String, SftpConnection>> connections) {
        this(connections, System::nanoTime);
    }

    SftpHealthIndicator(Supplier<Map<String, SftpConnection>> connections, LongSupplier nanoTime) {
        this.connections = connections;
        this.nanoTime = nanoTime;
    }

    @Override
    public synchronized Health health() {
        Map<String, SftpConnection> current = connections.get();
        results.keySet().retainAll(current.keySet());
        Health.Builder builder = Health.up();
        current.forEach((name, connection) -> {
            Result result = results.get(name);
            if (result == null || !result.connection().equals(connection)
                    || nanoTime.getAsLong() - result.time() >= KEEP_NANOS) {
                result = new Result(connection, check(connection), nanoTime.getAsLong());
                results.put(name, result);
            }
            builder.withDetail(name, result.error() == null ? "UP" : "DOWN: " + result.error());
            if (result.error() != null) {
                builder.down();
            }
        });
        return builder.build();
    }

    private static String check(SftpConnection connection) {
        try (SftpFileShare share = new SftpFileShare(connection)) {
            return null;
        } catch (RuntimeException e) {
            return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        }
    }
}
