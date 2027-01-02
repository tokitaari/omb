package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import io.github.tokitaari.omb.config.SftpConnection;
import io.github.tokitaari.omb.support.SftpServer;
import org.junit.jupiter.api.Test;
import org.springframework.boot.health.contributor.Status;

/** The health status of SFTP servers. See docs/testing/test-catalog.md (T-393). */
class SftpHealthIndicatorIT {

    /** T-393 */
    @Test
    void showsEachServerAndChecksAgainOnlyAfter30Seconds() {
        AtomicLong nanos = new AtomicLong();
        String hostKey = SftpServer.hostKey("ed25519");
        SftpConnection good = new SftpConnection(SftpServer.host(), SftpServer.port(), SftpServer.USER,
                SftpServer.PASSWORD, null, null, hostKey);
        SftpConnection gone = new SftpConnection("127.0.0.1", 1, "u", "p", null, null, hostKey);
        Map<String, SftpConnection> connections = new java.util.HashMap<>(Map.of("good", good, "gone", gone));
        SftpHealthIndicator health = new SftpHealthIndicator(() -> connections, nanos::get);

        assertThat(health.health().getStatus()).isEqualTo(Status.DOWN);
        assertThat(health.health().getDetails()).containsEntry("good", "UP");
        assertThat(health.health().getDetails().get("gone").toString()).startsWith("DOWN: cannot connect");

        connections.remove("gone");
        assertThat(health.health().getStatus()).isEqualTo(Status.UP);

        int logins = logins();
        health.health();
        assertThat(logins()).isEqualTo(logins);
        nanos.addAndGet(SftpHealthIndicator.KEEP_NANOS);
        health.health();
        assertThat(logins()).isEqualTo(logins + 1);
    }

    private static int logins() {
        return SftpServer.CONTAINER.getLogs().split("Accepted password", -1).length;
    }
}
