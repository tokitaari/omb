package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;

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
 * Files dropped on the SMB share become RabbitMQ messages, in file order, and are moved to
 * {@code .done/<day>/<hour>} afterwards (T-219, T-257). Hidden files (temporary uploads) are ignored.
 * See docs/testing/test-catalog.md (T-17, T-18).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=smb-to-rabbit",
        "omb.routes[0].source.type=smb",
        "omb.routes[0].source.connection=test",
        "omb.routes[0].source.directory=outbox",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.files"
})
@DirtiesContext
class SmbToRabbitMqBridgeIT {

    private static final String TODAY = java.time.LocalDate.now().toString();

    private static BrokerClient brokers;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.files");
    }

    @AfterAll
    static void cleanUp() {
        brokers.deleteRabbitQueue("omb.files");
        brokers.close();
    }

    @Test
    void filesBecomeMessagesInOrderAndAreMovedToDone() {
        brokers.writeSmbFile("outbox", "order-001.xml", "<order id=\"1\"/>");
        brokers.writeSmbFile("outbox", "order-002.xml", "<order id=\"2\"/>");
        brokers.writeSmbFile("outbox", "order-003.xml", "<order id=\"3\"/>");

        assertThat(brokers.receiveFromRabbit("omb.files", 3, 20_000))
                .containsExactly("<order id=\"1\"/>", "<order id=\"2\"/>", "<order id=\"3\"/>");
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> {
            assertThat(brokers.listSmbFiles("outbox")).noneMatch(name -> name.startsWith("order-"));
            assertThat(brokers.listDoneFiles("outbox")).map(path -> path.replaceAll("/\\d\\d/", "/"))
                    .containsExactly(TODAY + "/order-001.xml", TODAY + "/order-002.xml", TODAY + "/order-003.xml");
        });
        String moved = brokers.listDoneFiles("outbox").stream().filter(path -> path.endsWith("order-002.xml"))
                .findFirst().orElseThrow();
        assertThat(brokers.readSmbFile("outbox/.done/" + moved.substring(0, moved.lastIndexOf('/')), "order-002.xml"))
                .isEqualTo("<order id=\"2\"/>");
    }

    @Test
    void hiddenFilesAreIgnored() throws InterruptedException {
        brokers.writeSmbFile("outbox", ".upload-in-progress.xml", "partial");

        Thread.sleep(4_000);

        assertThat(brokers.receiveFromRabbit("omb.files", 1, 1_000)).isEmpty();
        assertThat(brokers.listSmbFiles("outbox")).contains(".upload-in-progress.xml");
    }
}
