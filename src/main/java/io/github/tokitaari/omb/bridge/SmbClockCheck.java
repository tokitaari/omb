package io.github.tokitaari.omb.bridge;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.connection.Connection;
import io.github.tokitaari.omb.config.SmbConnection;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Compares the clock of the bridge with the clock of each SMB file server, by default every
 * 5 minutes. The server sends its time when the connection starts. The gauge {@value #METRIC}
 * (Prometheus: {@code omb_smb_clock_offset_seconds}) shows the server time minus the bridge time.
 * A difference of more than the tolerance gives a warning in the log and in the health details.
 * <p>
 * The SMB sources do not need the same clocks (see {@link StableForReadLock}). But the times in
 * the log, the audit log and the day folders under {@code .done} are then wrong. A clock that
 * jumps can also be a sign of a bigger problem. Thus the bridge and the file servers must use NTP.
 */
public class SmbClockCheck {

    static final String METRIC = "omb.smb.clock.offset";

    private static final Logger LOG = LoggerFactory.getLogger(SmbClockCheck.class);

    /** Gets the server time minus the bridge time in milliseconds. */
    @FunctionalInterface
    public interface Probe {
        long offsetMillis(SmbConnection connection) throws IOException;
    }

    private final Supplier<Map<String, SmbConnection>> connections;
    private final MeterRegistry meters;
    private final long toleranceMillis;
    private final Probe probe;
    private final Map<String, Long> offsets = new ConcurrentHashMap<>();
    private final Map<String, Gauge> gauges = new ConcurrentHashMap<>();

    public SmbClockCheck(Supplier<Map<String, SmbConnection>> connections, MeterRegistry meters, Duration tolerance) {
        this(connections, meters, tolerance, SmbClockCheck::serverOffset);
    }

    SmbClockCheck(Supplier<Map<String, SmbConnection>> connections, MeterRegistry meters, Duration tolerance,
            Probe probe) {
        this.connections = connections;
        this.meters = meters;
        this.toleranceMillis = tolerance.toMillis();
        this.probe = probe;
    }

    /** Asks each SMB file server for its time and updates the gauges and the warnings. */
    @Scheduled(fixedDelayString = "${omb.smb-clock-check.interval:5m}", initialDelayString = "${omb.smb-clock-check.initial-delay:20s}")
    public void check() {
        Map<String, SmbConnection> current = connections.get();
        gauges.keySet().removeIf(name -> {
            if (current.containsKey(name)) {
                return false;
            }
            meters.remove(gauges.get(name));
            offsets.remove(name);
            return true;
        });
        current.forEach((name, connection) -> {
            gauges.computeIfAbsent(name, n -> Gauge.builder(METRIC, () -> offsetSeconds(n))
                    .description("Clock of the SMB file server minus the clock of the bridge; empty when the server is not reachable")
                    .baseUnit("seconds")
                    .tag("connection", n)
                    .register(meters));
            try {
                long offset = probe.offsetMillis(connection);
                offsets.put(name, offset);
                String warning = warning(name);
                if (warning != null) {
                    LOG.warn("SMB connection '{}' ({}): {}", name, connection.host(), warning);
                }
            } catch (IOException | RuntimeException e) {
                offsets.remove(name);
                LOG.debug("No clock check for SMB connection '{}': {}", name, e.toString());
            }
        });
    }

    private double offsetSeconds(String name) {
        Long offset = offsets.get(name);
        return offset == null ? Double.NaN : offset / 1000.0;
    }

    /** The warning for the connection, or null when its clock difference is in the tolerance or unknown. */
    public String warning(String name) {
        Long offset = offsets.get(name);
        if (offset == null || Math.abs(offset) <= toleranceMillis) {
            return null;
        }
        return "the clock of the file server differs by %+d s from the clock of the bridge (tolerance %d s). Use NTP on both."
                .formatted(offset / 1000, toleranceMillis / 1000);
    }

    /** Asks the server for its time; it sends the time in the reply to the first request. */
    static long serverOffset(SmbConnection connection) throws IOException {
        SmbConfig config = SmbConfig.builder().withTimeout(5, TimeUnit.SECONDS).build();
        try (SMBClient client = new SMBClient(config);
                Connection smb = client.connect(connection.host(), connection.port())) {
            Long bridgeMinusServer = smb.getConnectionContext().getTimeOffsetMillis();
            if (bridgeMinusServer == null) {
                throw new IOException("the server sent no time");
            }
            return -bridgeMinusServer;
        }
    }
}
