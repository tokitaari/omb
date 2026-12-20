package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.time.Duration;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import io.github.tokitaari.omb.config.SmbConnection;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

/**
 * The bridge compares its clock with the clock of each SMB file server. A difference of more than
 * the tolerance (default 60 s) gives a warning in the log and in the health details. The gauge
 * {@code omb_smb_clock_offset_seconds} shows the difference. See docs/testing/test-catalog.md (T-252).
 */
class SmbClockCheckTest {

    private final Map<String, SmbConnection> connections = new LinkedHashMap<>();
    private final Map<String, Object> answers = new HashMap<>();
    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final SmbClockCheck check = new SmbClockCheck(() -> connections, meters, Duration.ofSeconds(60),
            connection -> {
                Object answer = answers.get(connection.share());
                if (answer instanceof IOException e) {
                    throw e;
                }
                return (Long) answer;
            });

    private void server(String name, Object offsetMillisOrError) {
        connections.put(name, new SmbConnection(name, null, name, "omb", "secret", null));
        answers.put(name, offsetMillisOrError);
    }

    private double gauge(String connection) {
        return meters.get(SmbClockCheck.METRIC).tag("connection", connection).gauge().value();
    }

    @Test
    void aSmallDifferenceIsShownButGivesNoWarning() {
        server("nas", 1_500L);
        check.check();
        assertThat(gauge("nas")).isEqualTo(1.5);
        assertThat(check.warning("nas")).isNull();
    }

    @Test
    void aServerThatIsAheadOrBehindByMoreThanTheToleranceGivesAWarning() {
        // In the 12-hour test, the file server was 3.4 hours ahead of the bridge.
        server("ahead", 12_240_000L);
        server("behind", -61_000L);
        check.check();
        assertThat(gauge("ahead")).isEqualTo(12_240.0);
        assertThat(gauge("behind")).isEqualTo(-61.0);
        assertThat(check.warning("ahead")).contains("+12240 s").contains("NTP");
        assertThat(check.warning("behind")).contains("-61 s");
    }

    @Test
    void anUnreachableServerHasNoValue() {
        server("nas", 5_000L);
        check.check();
        answers.put("nas", new IOException("connection refused"));
        check.check();
        assertThat(gauge("nas")).isNaN();
        assertThat(check.warning("nas")).isNull();
    }

    @Test
    void aRemovedConnectionLosesItsGauge() {
        server("nas", 0L);
        check.check();
        connections.clear();
        check.check();
        assertThat(meters.find(SmbClockCheck.METRIC).gauges()).isEmpty();
    }
}
