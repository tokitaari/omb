package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A file is read only after it has been unchanged for the configured {@code stable-for}.
 * See docs/testing/test-catalog.md (T-73).
 * <p>
 * The clock check of the bridge reads the time of the real Samba server (T-252).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=slow-files",
        "omb.routes[0].source.type=smb",
        "omb.routes[0].source.connection=test",
        "omb.routes[0].source.directory=slow",
        "omb.routes[0].source.stable-for=5s",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.slow.files"
})
@DirtiesContext
class SmbStableForIT {

    private static BrokerClient brokers;

    @org.springframework.beans.factory.annotation.Autowired
    private SmbClockCheck clockCheck;

    @org.springframework.beans.factory.annotation.Autowired
    private io.micrometer.core.instrument.MeterRegistry meters;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.slow.files");
    }

    @AfterAll
    static void cleanUp() {
        brokers.deleteRabbitQueue("omb.slow.files");
        brokers.close();
    }

    @Test
    void aFileIsReadOnlyAfterItWasUnchangedForTheConfiguredTime() {
        brokers.writeSmbFile("slow", "order.xml", "<order/>");
        long written = System.currentTimeMillis();

        assertThat(brokers.receiveFromRabbit("omb.slow.files", 1, 3_000)).isEmpty();
        assertThat(brokers.receiveFromRabbit("omb.slow.files", 1, 15_000)).containsExactly("<order/>");
        assertThat(System.currentTimeMillis() - written).isGreaterThanOrEqualTo(5_000);
    }

    /** T-252 */
    @Test
    void theClockCheckReadsTheTimeOfTheSambaServer() {
        clockCheck.check();
        double offset = meters.get(SmbClockCheck.METRIC).tag("connection", "test").gauge().value();
        // Samba runs in a container on the same host: the same clock.
        assertThat(offset).isBetween(-5.0, 5.0);
        assertThat(clockCheck.warning("test")).isNull();
    }
}
