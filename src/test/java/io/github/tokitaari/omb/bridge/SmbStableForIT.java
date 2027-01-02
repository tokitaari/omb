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
 * <p>
 * An older file that changes while it waits stops the newer files, so the order stays (T-278).
 * <p>
 * The read lock finds a file that it knows on the share by the path of the listing (T-319).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=slow-files",
        "omb.routes[0].source.type=smb",
        "omb.routes[0].source.connection=test",
        "omb.routes[0].source.directory=slow",
        "omb.routes[0].source.stable-for=5s",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.slow.files",
        "omb.routes[1].id=ordered-files",
        "omb.routes[1].source.type=smb",
        "omb.routes[1].source.connection=test",
        "omb.routes[1].source.directory=ordered",
        "omb.routes[1].target.type=rabbitmq",
        "omb.routes[1].target.queue=omb.ordered.files"
})
@DirtiesContext
class SmbStableForIT {

    private static BrokerClient brokers;

    @org.springframework.beans.factory.annotation.Autowired
    private SmbClockCheck clockCheck;

    @org.springframework.beans.factory.annotation.Autowired
    private org.apache.camel.CamelContext camel;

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
        brokers.declareRabbitQueue("omb.ordered.files");
    }

    @AfterAll
    static void cleanUp() {
        brokers.deleteRabbitQueue("omb.slow.files");
        brokers.deleteRabbitQueue("omb.ordered.files");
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

    /** T-278 */
    @Test
    void newerFilesWaitForAnOlderFileThatChanges() throws InterruptedException {
        java.time.Instant first = java.time.Instant.now().minusSeconds(60);
        brokers.writeSmbFile("ordered", "a.txt", "a", first);
        brokers.writeSmbFile("ordered", "b.txt", "b", first.plusSeconds(1));
        brokers.writeSmbFile("ordered", "c.txt", "c", first.plusSeconds(2));
        // a.txt keeps its time, but its size changes for 4 s. b.txt and c.txt are ready after 1 s.
        String content = "a";
        long until = System.currentTimeMillis() + 4_000;
        while (System.currentTimeMillis() < until) {
            content += "a";
            brokers.writeSmbFile("ordered", "a.txt", content, first);
            Thread.sleep(300);
        }

        assertThat(brokers.receiveFromRabbit("omb.ordered.files", 3, 15_000)).containsExactly(content, "b", "c");
    }

    /** T-319 */
    @Test
    @SuppressWarnings("unchecked")
    void theReadLockFindsAKnownFileOnTheShareByThePathOfTheListing() throws Exception {
        StableForReadLock<?> lock = camel.getRegistry().lookupByNameAndType(
                StableForReadLock.beanName("slow-files"), StableForReadLock.class);
        brokers.writeSmbFile("slow", "known.txt", "k");
        String path = null;
        long until = System.currentTimeMillis() + 4_000;
        while (path == null && System.currentTimeMillis() < until) {
            path = lock.watchedPaths().stream().filter(p -> p.endsWith("known.txt")).findFirst().orElse(null);
            Thread.sleep(100);
        }
        assertThat(path).as("the source lists known.txt and waits 5 s").isNotNull();

        java.lang.reflect.Field field =
                org.apache.camel.component.file.GenericFileConsumer.class.getDeclaredField("operations");
        field.setAccessible(true);
        org.apache.camel.component.file.GenericFileOperations<?> share =
                (org.apache.camel.component.file.GenericFileOperations<?>) field.get(
                        camel.getRoute("slow-files").getConsumer());
        assertThat(share.existsFile(path)).isTrue();
        assertThat(share.existsFile(path + ".gone")).isFalse();
    }
}
