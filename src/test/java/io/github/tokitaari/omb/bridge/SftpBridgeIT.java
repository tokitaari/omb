package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import io.github.tokitaari.omb.config.ActiveConfiguration;
import io.github.tokitaari.omb.configstore.ConnectionTester;
import io.github.tokitaari.omb.deadletter.DeadLetter;
import io.github.tokitaari.omb.deadletter.DeadLetterService;
import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.SftpServer;
import io.github.tokitaari.omb.support.TestInfrastructure;
import io.github.tokitaari.omb.ui.AuditLog;
import io.github.tokitaari.omb.ui.RouteOverview;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Routes with SFTP sources, targets and dead letters at a real OpenSSH server. See
 * docs/testing/test-catalog.md (T-394 to T-400, T-404).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=sftp-in",
        "omb.routes[0].source.type=sftp",
        "omb.routes[0].source.connection=partner",
        "omb.routes[0].source.directory=in",
        "omb.routes[0].source.done-retention=7d",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.sftp.out",
        // By key, absolute path with special characters.
        "omb.routes[1].id=sftp-out",
        "omb.routes[1].source.type=rabbitmq",
        "omb.routes[1].source.queue=omb.sftp.in",
        "omb.routes[1].target.type=sftp",
        "omb.routes[1].target.connection=bykey",
        "omb.routes[1].target.directory=/home/omb/out box/ä #1% {a}|^[b]`+",
        "omb.routes[1].target.file-name=$simple{header.name}",
        "omb.routes[1].redelivery.max-redeliveries=0",
        "omb.routes[1].dead-letter.type=sftp",
        "omb.routes[1].dead-letter.connection=partner",
        "omb.routes[1].dead-letter.directory=errors-out",
        "omb.routes[1].dead-letter.file-name=$simple{header.name}",
        // The target queue does not exist at first, so each file becomes a dead letter.
        "omb.routes[2].id=sftp-failing",
        "omb.routes[2].source.type=sftp",
        "omb.routes[2].source.connection=bykey",
        "omb.routes[2].source.directory=/home/omb/failing in",
        "omb.routes[2].source.after-read=delete",
        "omb.routes[2].target.type=rabbitmq",
        "omb.routes[2].target.queue=omb.sftp.late",
        "omb.routes[2].redelivery.max-redeliveries=0",
        "omb.routes[2].dead-letter.type=sftp",
        "omb.routes[2].dead-letter.connection=partner",
        "omb.routes[2].dead-letter.directory=errors",
        "omb.sftp.impostor.username=omb",
        "omb.sftp.impostor.password=omb-secret",
        "omb.sftp.impostor.host-key=ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl",
        "omb.routes[3].id=sftp-impostor",
        "omb.routes[3].source.type=sftp",
        "omb.routes[3].source.connection=impostor",
        "omb.routes[3].source.directory=impostor",
        "omb.routes[3].target.type=rabbitmq",
        "omb.routes[3].target.queue=omb.sftp.out",
        "omb.routes[5].id=sftp-file-as-directory",
        "omb.routes[5].source.type=sftp",
        "omb.routes[5].source.connection=partner",
        "omb.routes[5].source.directory=impostor/secret.txt",
        "omb.routes[5].target.type=rabbitmq",
        "omb.routes[5].target.queue=omb.sftp.out",
        "omb.routes[4].id=sftp-to-smb",
        "omb.routes[4].source.type=sftp",
        "omb.routes[4].source.connection=partner",
        "omb.routes[4].source.directory=to-smb",
        "omb.routes[4].target.type=smb",
        "omb.routes[4].target.connection=test",
        "omb.routes[4].target.directory=from-sftp",
        "omb.routes[4].dead-letter.type=smb",
        "omb.routes[4].dead-letter.connection=test",
        "omb.routes[4].dead-letter.directory=sftp-errors",
        "omb.done-retention.initial-delay=1h"
})
@org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
@DirtiesContext
class SftpBridgeIT {

    private static BrokerClient brokers;

    @Autowired
    org.springframework.test.web.servlet.MockMvc mvc;

    @Autowired
    DeadLetterService deadLetters;

    @Autowired
    ConnectionTester tester;

    @Autowired
    ActiveConfiguration configuration;

    @Autowired
    RouteOverview overview;

    @Autowired
    AuditLog audit;

    @Autowired
    MeterRegistry meters;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
        SftpServer.register(registry);
        registry.add("omb.sftp.impostor.host", SftpServer::host);
        registry.add("omb.sftp.impostor.port", SftpServer::port);
        SftpServer.write("impostor", "secret.txt", "x", Instant.now().minusSeconds(60));
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.sftp.in");
        brokers.declareRabbitQueue("omb.sftp.out");
    }

    @AfterAll
    static void cleanUp() {
        for (String queue : List.of("omb.sftp.in", "omb.sftp.out", "omb.sftp.late")) {
            brokers.deleteRabbitQueue(queue);
        }
        brokers.close();
    }

    /** T-394 */
    @Test
    void readsFilesInOrderAndMovesThemToTheDoneFolder() {
        Instant old = Instant.now().minusSeconds(600);
        // Hidden files can still be in upload, so the bridge does not read them.
        SftpServer.write("in", ".partial", "no", old);
        SftpServer.write("in", "z.txt", "1", old);
        SftpServer.write("in", "b.txt", "3", old.plusSeconds(5));
        SftpServer.write("in", "a.txt", "2", old.plusSeconds(5));
        SftpServer.write("in", "0.txt", "4", old.plusSeconds(9));

        assertThat(brokers.receiveFromRabbit("omb.sftp.out", 4, 20_000)).containsExactly("1", "2", "3", "4");
        String today = LocalDate.now(ZoneId.systemDefault()).toString();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(SftpServer.files("in"))
                .contains(".partial").doesNotContain("z.txt", "0.txt")
                .anyMatch(path -> path.matches("\\.done/" + today + "/\\d\\d/z\\.txt")));
        SftpServer.run("rm /home/omb/in/.partial");

        // A new file with the same name is a new message, and its old copy in .done is replaced.
        SftpServer.write("in", "z.txt", "again", old.plusSeconds(20));
        assertThat(brokers.receiveFromRabbit("omb.sftp.out", 1, 15_000)).containsExactly("again");
        await().atMost(Duration.ofSeconds(10)).until(() -> !SftpServer.files("in").contains("z.txt"));
    }

    /** T-395 */
    @Test
    void writesFilesAndParksAFileNameThatLeavesTheDirectory() {
        brokers.publishToRabbitWithHeaders("omb.sftp.in", "one", Map.of("name", "sub:1/a b.txt"));
        await().atMost(Duration.ofSeconds(20)).until(
                () -> SftpServer.files("out box/ä #1% {a}|^[b]`+").equals(List.of("sub:1/a b.txt")));
        assertThat(SftpServer.read("out box/ä #1% {a}|^[b]`+/sub:1", "a b.txt")).isEqualTo("one");
        // The same name again replaces the file.
        brokers.publishToRabbitWithHeaders("omb.sftp.in", "two", Map.of("name", "sub:1/a b.txt"));
        await().atMost(Duration.ofSeconds(20)).ignoreExceptions().until(
                () -> SftpServer.read("out box/ä #1% {a}|^[b]`+/sub:1", "a b.txt").equals("two"));

        brokers.publishToRabbitWithHeaders("omb.sftp.in", "bad", Map.of("name", "../../escape.txt"));
        await().atMost(Duration.ofSeconds(20)).until(() -> deadLetters.list("sftp-out", 10).size() == 1);
        DeadLetter parked = deadLetters.list("sftp-out", 10).get(0);
        assertThat(parked.bodyText()).isEqualTo("bad");
        // A dead letter is always directly in its directory.
        assertThat(parked.id()).isEqualTo("%2E.%2F..%2Fescape.txt");
        deadLetters.delete("sftp-out", parked.id(), "ada");
        assertThat(deadLetters.list("sftp-out", 10)).isEmpty();
        assertThat(SftpServer.files("errors-out")).isEmpty();
        assertThat(SftpServer.files("")).doesNotContain("escape.txt");
    }

    /** T-396 */
    @Test
    void parksFilesAndResendsThemToTheSource() {
        Instant old = Instant.now().minusSeconds(600);
        SftpServer.write("failing in", "order 1.xml", "<o/>", old);
        await().atMost(Duration.ofSeconds(20)).until(() -> deadLetters.list("sftp-failing", 10).size() == 1);
        await().atMost(Duration.ofSeconds(20)).until(() -> SftpServer.files("failing in").isEmpty());
        assertThat(deadLetters.find("sftp-failing", "order 1.xml").bodyText()).isEqualTo("<o/>");

        brokers.declareRabbitQueue("omb.sftp.late");
        deadLetters.resend("sftp-failing", "order 1.xml", "ada");
        assertThat(brokers.receiveFromRabbit("omb.sftp.late", 1, 20_000)).containsExactly("<o/>");
        assertThat(deadLetters.list("sftp-failing", 10)).isEmpty();
        assertThat(SftpServer.files("errors")).isEmpty();
        brokers.deleteRabbitQueue("omb.sftp.late");
    }

    /** T-404 */
    @Test
    void handlesDeadLettersWithEachFileNameAndContent() throws Exception {
        // Not valid UTF-8, so a conversion to text changes it.
        SftpServer.run("cd /home/omb && mkdir -p 'failing in' && printf 'PK\\303\\050\\377' > .b && chown -R omb . && mv .b \"$1\"",
                "failing in/position-1 ä?;100%.zip");
        await().atMost(Duration.ofSeconds(20)).until(() -> deadLetters.list("sftp-failing", 10).size() == 1);
        DeadLetter parked = deadLetters.find("sftp-failing", "position-1 ä?;100%.zip");
        assertThat(parked.text()).isFalse();
        // The link of the page works for this name.
        String page = mvc.perform(get("/routes/sftp-failing/dead-letters").with(user("olga").roles("OPERATOR")))
                .andReturn().getResponse().getContentAsString();
        var link = java.util.regex.Pattern.compile("href=\"([^\"]*/content[^\"]*)\"").matcher(page);
        assertThat(link.find()).isTrue();
        assertThat(mvc.perform(get(java.net.URI.create(link.group(1).replace("&amp;", "&")))
                .with(user("olga").roles("OPERATOR"))).andReturn().getResponse().getContentAsByteArray())
                .isEqualTo(parked.body());

        brokers.declareRabbitQueue("omb.sftp.late");
        // The source deletes its file after the dead letter is there. A resend writes the same name.
        await().atMost(Duration.ofSeconds(20)).until(() -> SftpServer.files("failing in").isEmpty());
        deadLetters.resend("sftp-failing", parked.id(), "ada");
        assertThat(brokers.receiveBytesFromRabbit("omb.sftp.late", 20_000))
                .isEqualTo(new byte[] {'P', 'K', (byte) 0xC3, 0x28, (byte) 0xFF});
        brokers.deleteRabbitQueue("omb.sftp.late");

        SftpServer.write("failing in", "position-2?\u0085.xml", "x", Instant.now().minusSeconds(600));
        await().atMost(Duration.ofSeconds(20)).until(() -> deadLetters.list("sftp-failing", 10).size() == 1);
        assertThat(deadLetters.list("sftp-failing", 10).get(0).id()).isEqualTo("position-2?%C2%85.xml");
        assertThat(deadLetters.expire("sftp-failing", Instant.now().plusSeconds(60))).isEqualTo(1);
        assertThat(SftpServer.files("errors")).isEmpty();
        for (String bad : List.of("../in/x", "a/b", ".hidden", "..", "a\\b", " ")) {
            org.assertj.core.api.Assertions.assertThatThrownBy(() -> deadLetters.find("sftp-failing", bad))
                    .as(bad).hasMessage("invalid dead-letter id");
        }
    }

    /** T-404 */
    @Test
    void parksAFileOnAnSmbShareThatDoesNotAllowItsName() {
        SftpServer.write("to-smb", "report_10:30.csv", "csv", Instant.now().minusSeconds(600));
        await().atMost(Duration.ofSeconds(20)).until(() -> deadLetters.list("sftp-to-smb", 10).size() == 1);
        DeadLetter parked = deadLetters.list("sftp-to-smb", 10).get(0);
        assertThat(parked.id()).isEqualTo("report_10%3A30.csv");
        assertThat(parked.bodyText()).isEqualTo("csv");
        await().atMost(Duration.ofSeconds(20)).until(() -> SftpServer.files("to-smb").stream().allMatch(f -> f.startsWith(".")));
        // With the changed name, the target accepts the file.
        deadLetters.resend("sftp-to-smb", parked.id(), "ada");
        await().atMost(Duration.ofSeconds(20)).until(() -> brokers.listSmbFiles("from-sftp").contains("report_10%3A30.csv"));
    }

    /** T-404 */
    @Test
    void doesNotShowTheTargetOfALinkInTheDeadLetterFolder() {
        SftpServer.run("cd /home/omb && mkdir -p errors-out && echo secret > outside.txt && ln -s ../outside.txt errors-out/link.txt"
                + " && chown -hR omb errors-out");
        assertThat(deadLetters.list("sftp-out", 100)).noneMatch(d -> d.id().equals("link.txt"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> deadLetters.find("sftp-out", "link.txt"))
                .hasMessageContaining("link.txt");
        SftpServer.run("rm /home/omb/errors-out/link.txt");
    }

    /** T-397 */
    @Test
    void refusesAServerWithAnotherHostKey() {
        await().during(Duration.ofSeconds(4)).atMost(Duration.ofSeconds(10))
                .until(() -> SftpServer.files("impostor").equals(List.of("secret.txt")));
        assertThat(overview.connections()).containsEntry("sftp", "DOWN");

        List<ConnectionTester.Check> checks = tester.test(configuration.get());
        assertThat(checks).filteredOn(c -> c.route().equals("sftp-impostor") && c.role().equals("source"))
                .singleElement().satisfies(check -> {
                    assertThat(check.ok()).isFalse();
                    assertThat(check.detail()).contains("SHA256:", "Ask the operator of the server");
                });
        assertThat(checks).filteredOn(c -> c.route().equals("sftp-file-as-directory") && c.role().equals("source"))
                .singleElement().satisfies(check -> {
                    assertThat(check.ok()).isFalse();
                    assertThat(check.detail()).contains("is a file, not a directory");
                });
        assertThat(checks).filteredOn(c -> c.route().equals("sftp-out") && c.role().equals("target"))
                .singleElement().satisfies(check -> {
                    assertThat(check.ok()).isTrue();
                    assertThat(check.endpoint()).isEqualTo("sftp:bykey:/home/omb/out box/ä #1% {a}|^[b]`+");
                });
    }

    /** T-398 */
    @Test
    void keepsAllFilesAndTheirOrderWhenTheServerEndsTheConnections() {
        Instant start = Instant.now().minusSeconds(3600);
        List<String> expected = new ArrayList<>();
        for (int i = 0; i < 30; i++) {
            SftpServer.write("in", "burst-%02d.txt".formatted(i), "burst " + i, start.plusSeconds(i));
            expected.add("burst " + i);
            if (i % 10 == 5) {
                SftpServer.endSessions();
            }
        }
        List<String> received = brokers.receiveFromRabbit("omb.sftp.out", 30, 60_000);
        assertThat(received).containsExactlyElementsOf(expected);
        assertThat(brokers.receiveFromRabbit("omb.sftp.out", 1, 3_000)).isEmpty();
    }

    /** T-399 */
    @Test
    void deletesOldMovedFiles() {
        Instant old = Instant.parse("2025-12-01T00:00:00Z");
        SftpServer.write("in/.done/2026-01-02/07", "a.txt", "a", old);
        SftpServer.write("in/.done/2026-01-03/07", "b.txt", "b", old);
        SftpServer.write("in/.done/archive", "c.txt", "c", old);
        Map<String, Integer> deleted = new DoneRetention(configuration, audit, meters,
                Clock.fixed(Instant.parse("2026-01-10T12:00:00Z"), ZoneId.of("UTC"))).run();
        assertThat(deleted).containsExactly(Map.entry("sftp-in", 1));
        assertThat(SftpServer.files("in/.done")).contains("2026-01-03/07/b.txt", "archive/c.txt")
                .doesNotContain("2026-01-02/07/a.txt");
    }

    /** T-400 */
    @Test
    void movesAFileToAnSmbShare() {
        SftpServer.write("to-smb", "invoice.pdf", "pdf", Instant.now().minusSeconds(60));
        await().atMost(Duration.ofSeconds(20)).until(() -> brokers.listSmbFiles("from-sftp").contains("invoice.pdf"));
        assertThat(brokers.readSmbFile("from-sftp", "invoice.pdf")).isEqualTo("pdf");
    }
}
