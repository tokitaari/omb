package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Year;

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
 * File-name expressions as you write them in Spring configuration. {@code $simple{...}} works. The
 * bridge refuses a name that SMB cannot store as a plain file, and does not write the file where no
 * person finds it. Here the name has a colon, which SMB uses for an alternate data stream. The bridge
 * also parks a name from message data that goes out of the target directory. It writes nothing outside.
 * See docs/testing/test-catalog.md (T-20, T-21, T-145).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=dated-files",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.fn.dated",
        "omb.routes[0].target.type=smb",
        "omb.routes[0].target.connection=test",
        "omb.routes[0].target.directory=fn-dated",
        "omb.routes[0].target.file-name=report-$simple{date:now:yyyy}-$simple{header.CamelSpringRabbitmqMessageId}.txt",
        "omb.routes[1].id=bad-file-name",
        "omb.routes[1].source.type=rabbitmq",
        "omb.routes[1].source.queue=omb.fn.bad",
        "omb.routes[1].target.type=smb",
        "omb.routes[1].target.connection=test",
        "omb.routes[1].target.directory=fn-bad",
        "omb.routes[1].target.file-name=bad:name.txt",
        "omb.routes[1].redelivery.max-redeliveries=1",
        "omb.routes[1].redelivery.initial-delay=100ms",
        "omb.routes[1].dead-letter.type=rabbitmq",
        "omb.routes[1].dead-letter.queue=omb.fn.dlq",
        "omb.routes[2].id=name-from-header",
        "omb.routes[2].source.type=rabbitmq",
        "omb.routes[2].source.queue=omb.fn.header",
        "omb.routes[2].target.type=smb",
        "omb.routes[2].target.connection=test",
        "omb.routes[2].target.directory=fn-header/inbox",
        "omb.routes[2].target.file-name=$simple{header.orderFile}",
        "omb.routes[2].dead-letter.type=rabbitmq",
        "omb.routes[2].dead-letter.queue=omb.fn.header.dlq"
})
@DirtiesContext
class SmbFileNameIT {

    private static BrokerClient brokers;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.fn.dated");
        brokers.declareRabbitQueue("omb.fn.bad");
        brokers.declareRabbitQueue("omb.fn.dlq");
        brokers.declareRabbitQueue("omb.fn.header");
        brokers.declareRabbitQueue("omb.fn.header.dlq");
    }

    @AfterAll
    static void cleanUp() {
        brokers.deleteRabbitQueue("omb.fn.dated");
        brokers.deleteRabbitQueue("omb.fn.bad");
        brokers.deleteRabbitQueue("omb.fn.dlq");
        brokers.deleteRabbitQueue("omb.fn.header");
        brokers.deleteRabbitQueue("omb.fn.header.dlq");
        brokers.close();
    }

    @Test
    void simpleExpressionsInSpringConfigurationAreEvaluatedByCamel() {
        brokers.publishBytesToRabbit("omb.fn.dated", "annual report", "r7");

        String expected = "report-" + Year.now() + "-r7.txt";
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(brokers.listSmbFiles("fn-dated")).containsExactly(expected));
        assertThat(brokers.readSmbFile("fn-dated", expected)).isEqualTo("annual report");
    }

    @Test
    void invalidFileNameIsRejectedAndMessageParkedInsteadOfLost() {
        brokers.publishBytesToRabbit("omb.fn.bad", "must not vanish", null);

        assertThat(brokers.receiveFromRabbit("omb.fn.dlq", 1, 15_000)).containsExactly("must not vanish");
        assertThat(brokers.listSmbFiles("fn-bad")).isEmpty();
    }

    @Test
    void fileNameFromMessageDataCannotLeaveTheTargetDirectory() {
        brokers.writeSmbFile("fn-header", "keep.txt", "original");
        brokers.publishToRabbitWithHeaders("omb.fn.header", "attack", java.util.Map.of("orderFile", "../keep.txt"));
        brokers.publishToRabbitWithHeaders("omb.fn.header", "fine", java.util.Map.of("orderFile", "day/order-1.txt"));

        assertThat(brokers.receiveFromRabbit("omb.fn.header.dlq", 1, 15_000)).containsExactly("attack");
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() ->
                assertThat(brokers.readSmbFile("fn-header\\inbox\\day", "order-1.txt")).isEqualTo("fine"));
        assertThat(brokers.readSmbFile("fn-header", "keep.txt")).isEqualTo("original");
        assertThat(brokers.listSmbFiles("fn-header")).containsExactly("keep.txt");
    }
}
