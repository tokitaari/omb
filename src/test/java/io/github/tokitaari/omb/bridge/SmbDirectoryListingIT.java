package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.apache.camel.CamelContext;
import org.apache.camel.component.smb.SmbEndpoint;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * An SMB source sees each new file at the next poll, also after it moved the files before.
 * The SMB client caches directory listings while it holds an SMB 3 directory lease, and Samba
 * did not end the lease when files changed, so the route saw an old listing: it waited
 * {@code readLockTimeout} for files it had already moved and did not see new files for up to
 * 13 minutes (load test, 2026-12-17). So the bridge switches directory leases off.
 * See docs/testing/test-catalog.md (T-216).
 */
@SpringBootTest(properties = {
        "omb.rabbitmq.enabled=false",
        "omb.ibmmq.enabled=false",
        "spring.rabbitmq.host=127.0.0.1",
        "spring.rabbitmq.port=1",
        "omb.ibmmq.conn-name=127.0.0.1(1)",
        "omb.routes[0].id=listing",
        "omb.routes[0].source.type=smb",
        "omb.routes[0].source.connection=test",
        "omb.routes[0].source.directory=listing-in",
        "omb.routes[0].target.type=smb",
        "omb.routes[0].target.connection=test",
        "omb.routes[0].target.directory=listing-out"
})
@DirtiesContext
class SmbDirectoryListingIT {

    private static final int FILES = 8;

    private static BrokerClient smb;

    @Autowired
    CamelContext camel;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.registerDatabaseAndSmb(registry);
    }

    @BeforeAll
    static void prepare() {
        smb = new BrokerClient();
    }

    @AfterAll
    static void cleanUp() {
        smb.close();
    }

    @Test
    void theSourceAndTheTargetUseNoDirectoryLeases() {
        List<SmbEndpoint> endpoints = camel.getEndpoints().stream()
                .filter(SmbEndpoint.class::isInstance).map(SmbEndpoint.class::cast).toList();
        assertThat(endpoints).hasSize(2);
        assertThat(endpoints).allSatisfy(endpoint -> assertThat(
                endpoint.getConfiguration().createSmbConfig().isDirectoryLeasingEnabled()).isFalse());
    }

    @Test
    void eachNewFileIsMovedSoonAfterTheFilesBeforeIt() {
        List<Long> delays = new ArrayList<>();
        for (int i = 1; i <= FILES; i++) {
            String name = "file-" + i + ".txt";
            long written = System.nanoTime();
            smb.writeSmbFile("listing-in", name, "content " + i);
            Awaitility.await("file " + i).atMost(Duration.ofSeconds(30)).pollInterval(Duration.ofMillis(200))
                    .until(() -> smb.listSmbFiles("listing-out").contains(name));
            delays.add(Duration.ofNanos(System.nanoTime() - written).toMillis());
        }
        // stable-for is 1 s and the poll delay 1 s: a file needs about 2 to 3 s.
        assertThat(delays).as("milliseconds from write to target per file").allMatch(delay -> delay < 6_000);
        assertThat(smb.listSmbFiles("listing-in")).isEmpty();
    }
}
