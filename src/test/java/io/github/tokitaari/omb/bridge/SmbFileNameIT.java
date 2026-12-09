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
 * File-name expressions as written in Spring configuration: {@code $simple{...}} works, and a name
 * that SMB cannot store as a plain file (here a colon, which SMB treats as an alternate data
 * stream) is rejected instead of being written where nobody finds it.
 * See docs/testing/test-catalog.md (T-20, T-21).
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
        "omb.routes[1].dead-letter.queue=omb.fn.dlq"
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
    }

    @AfterAll
    static void cleanUp() {
        brokers.deleteRabbitQueue("omb.fn.dated");
        brokers.deleteRabbitQueue("omb.fn.bad");
        brokers.deleteRabbitQueue("omb.fn.dlq");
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
}
