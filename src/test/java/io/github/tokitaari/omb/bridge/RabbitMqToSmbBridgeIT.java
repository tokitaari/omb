package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;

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
 * The bridge writes RabbitMQ messages as files to the SMB share, one file for each message. The
 * configured expression gives the name. The write is atomic, so no temporary files stay.
 * See docs/testing/test-catalog.md (T-19).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=rabbit-to-smb",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.to.files",
        "omb.routes[0].target.type=smb",
        "omb.routes[0].target.connection=test",
        "omb.routes[0].target.directory=inbox",
        "omb.routes[0].target.file-name=msg-${header.CamelSpringRabbitmqMessageId}.txt"
})
@DirtiesContext
class RabbitMqToSmbBridgeIT {

    private static BrokerClient brokers;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.to.files");
    }

    @AfterAll
    static void cleanUp() {
        brokers.deleteRabbitQueue("omb.to.files");
        brokers.close();
    }

    @Test
    void eachMessageBecomesOneCompleteFile() {
        brokers.publishBytesToRabbit("omb.to.files", "Lieferschein 1", "a1");
        brokers.publishBytesToRabbit("omb.to.files", "Lieferschein 2", "a2");

        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(brokers.listSmbFiles("inbox")).isEqualTo(List.of("msg-a1.txt", "msg-a2.txt")));
        assertThat(brokers.readSmbFile("inbox", "msg-a1.txt")).isEqualTo("Lieferschein 1");
        assertThat(brokers.readSmbFile("inbox", "msg-a2.txt")).isEqualTo("Lieferschein 2");
    }
}
