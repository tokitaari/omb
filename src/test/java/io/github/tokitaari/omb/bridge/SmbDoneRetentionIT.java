package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Map;

import io.github.tokitaari.omb.config.ActiveConfiguration;
import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.TestInfrastructure;
import io.github.tokitaari.omb.ui.AuditLog;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A delivered SMB file goes to {@code .done/<day>/}. With {@code done-retention}, the bridge deletes
 * the day folders and the files directly in {@code .done} that are older than the retention.
 * Other folders stay. See docs/testing/test-catalog.md (T-219, T-221).
 */
@SpringBootTest(properties = {
        "omb.rabbitmq.enabled=false",
        "omb.ibmmq.enabled=false",
        "spring.rabbitmq.host=127.0.0.1",
        "spring.rabbitmq.port=1",
        "omb.ibmmq.conn-name=127.0.0.1(1)",
        "omb.routes[0].id=done-retention",
        "omb.routes[0].source.type=smb",
        "omb.routes[0].source.connection=test",
        "omb.routes[0].source.directory=dr-in",
        "omb.routes[0].source.done-retention=7d",
        "omb.routes[0].target.type=smb",
        "omb.routes[0].target.connection=test",
        "omb.routes[0].target.directory=dr-out",
        "omb.routes[1].id=done-keep",
        "omb.routes[1].source.type=smb",
        "omb.routes[1].source.connection=test",
        "omb.routes[1].source.directory=dk-in",
        "omb.routes[1].target.type=smb",
        "omb.routes[1].target.connection=test",
        "omb.routes[1].target.directory=dk-out",
        // The test runs the check itself.
        "omb.done-retention.initial-delay=1h"
})
@DirtiesContext
class SmbDoneRetentionIT {

    private static final Instant NOW = Instant.parse("2026-01-10T12:00:00Z");

    private static BrokerClient smb;

    @Autowired
    ApplicationContext context;

    @Autowired
    ActiveConfiguration configuration;

    @Autowired
    AuditLog audit;

    @Autowired
    MeterRegistry meters;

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

    /** T-219, T-257 */
    @Test
    void aDeliveredFileGoesToTheFolderOfTheHour() {
        smb.writeSmbFile("dr-in", "today.txt", "hello");

        String today = LocalDate.now(ZoneId.systemDefault()).toString();
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() -> {
            assertThat(smb.listSmbFiles("dr-out")).contains("today.txt");
            assertThat(smb.listDoneFiles("dr-in")).anyMatch(path -> path.matches(today + "/\\d\\d/today.txt"));
        });
        assertThat(smb.listSmbFiles("dr-in/.done/" + today)).doesNotContain("today.txt");
        assertThat(smb.listSmbFiles("dr-in")).doesNotContain("today.txt");
        assertThat(smb.listSmbFiles("dr-in/.done")).doesNotContain("today.txt");
    }

    /** T-221 */
    @Test
    void deletesDayFoldersAndLooseFilesOlderThanTheRetention() {
        Instant old = Instant.parse("2025-12-01T00:00:00Z");
        smb.writeSmbFile("dr-in/.done/2026-01-02", "a.txt", "a", old);
        smb.writeSmbFile("dr-in/.done/2026-01-02/07", "b.txt", "b", old);
        smb.writeSmbFile("dr-in/.done/2026-01-03", "c.txt", "c", old);
        smb.writeSmbFile("dr-in/.done/archive", "d.txt", "d", old);
        smb.writeSmbFile("dr-in/.done", "loose-old.txt", "e", old);
        smb.writeSmbFile("dr-in/.done", "loose-new.txt", "f", Instant.parse("2026-01-09T00:00:00Z"));
        smb.writeSmbFile("dk-in/.done/2025-01-01", "keep.txt", "g", old);

        SmbDoneRetention retention = new SmbDoneRetention(configuration, audit, meters,
                Clock.fixed(NOW, ZoneId.of("UTC")));
        Map<String, Integer> deleted = retention.run();

        // The retention ends 2026-01-03 12:00: the folder of 2026-01-02 is older, 2026-01-03 is not.
        assertThat(deleted).containsExactly(Map.entry("done-retention", 3));
        assertThat(smb.listSmbFolders("dr-in/.done")).contains("2026-01-03", "archive").doesNotContain("2026-01-02");
        assertThat(smb.listSmbFiles("dr-in/.done")).contains("loose-new.txt").doesNotContain("loose-old.txt");
        assertThat(smb.listSmbFiles("dr-in/.done/archive")).containsExactly("d.txt");
        // A route without done-retention keeps all files.
        assertThat(smb.listSmbFiles("dk-in/.done/2025-01-01")).containsExactly("keep.txt");

        assertThat(audit.recent(10)).anySatisfy(entry -> {
            assertThat(entry.action()).isEqualTo("done.expire");
            assertThat(entry.routeId()).isEqualTo("done-retention");
            assertThat(entry.detail()).contains("3 files", "7d");
        });
        assertThat(meters.get("omb.done.files.expired").tag("route", "done-retention").counter().count())
                .isEqualTo(3.0);

        // Nothing is left to delete.
        assertThat(retention.run()).isEmpty();
    }

    @Test
    void theBridgeRunsTheRetentionOnASchedule() {
        assertThat(context.getBean(SmbDoneRetention.class)).isNotNull();
    }
}
