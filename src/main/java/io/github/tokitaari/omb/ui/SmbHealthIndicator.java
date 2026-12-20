package io.github.tokitaari.omb.ui;

import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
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
 * {@code /actuator/health}; not part of readiness. A clock difference to the file server (see
 * {@code SmbClockCheck}) shows as a warning; the status stays UP.
 */
public class SmbHealthIndicator implements HealthIndicator {

    private final Supplier<Map<String, SmbConnection>> connections;
    private final Function<String, String> clockWarnings;
    private final SmbConfig config = SmbConfig.builder().withTimeout(5, TimeUnit.SECONDS).build();

    public SmbHealthIndicator(Supplier<Map<String, SmbConnection>> connections) {
        this(connections, name -> null);
    }

    /** With clockWarnings: the warning of the clock check for a connection, or null. */
    public SmbHealthIndicator(Supplier<Map<String, SmbConnection>> connections, Function<String, String> clockWarnings) {
        this.connections = connections;
        this.clockWarnings = clockWarnings;
    }

    @Override
    public Health health() {
        Health.Builder builder = Health.up();
        connections.get().forEach((name, connection) -> {
            String error = check(connection);
            String clock = error == null ? clockWarnings.apply(name) : null;
            builder.withDetail(name, error != null ? "DOWN: " + error : clock == null ? "UP" : "UP, WARNING: " + clock);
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
