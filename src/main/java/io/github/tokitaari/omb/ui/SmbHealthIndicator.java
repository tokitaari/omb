package io.github.tokitaari.omb.ui;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.Share;
import io.github.tokitaari.omb.config.SmbConnection;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

/**
 * Checks that every configured SMB share can be reached. Shown in the web UI and at
 * {@code /actuator/health}; not part of readiness.
 */
public class SmbHealthIndicator implements HealthIndicator {

    private final Supplier<Map<String, SmbConnection>> connections;
    private final SmbConfig config = SmbConfig.builder().withTimeout(5, TimeUnit.SECONDS).build();

    public SmbHealthIndicator(Supplier<Map<String, SmbConnection>> connections) {
        this.connections = connections;
    }

    @Override
    public Health health() {
        Health.Builder builder = Health.up();
        connections.get().forEach((name, connection) -> {
            String error = check(connection);
            builder.withDetail(name, error == null ? "UP" : "DOWN: " + error);
            if (error != null) {
                builder.down();
            }
        });
        return builder.build();
    }

    private String check(SmbConnection connection) {
        try (SMBClient client = new SMBClient(config);
                Connection smb = client.connect(connection.host(), connection.port())) {
            Session session = smb.authenticate(new AuthenticationContext(connection.username(),
                    connection.password().toCharArray(), connection.domain()));
            try (Share share = session.connectShare(connection.share())) {
                return null;
            }
        } catch (Exception e) {
            return e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
        }
    }
}
