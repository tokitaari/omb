package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;

import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.BrokerClient.ReceivedMessage;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

/**
 * A dead-lettered message carries why, where and when it failed, and each dead letter is counted
 * in Prometheus per route so monitoring can alert. See docs/testing/test-catalog.md (T-31 to T-33).
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "omb.routes[0].id=dli-rabbit",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.dli.in",
        "omb.routes[0].target.type=rabbitmq",
        // The target queue does not exist. This is a failure of the surroundings, so the bridge retries it.
        // A failing transform is a message error, and the bridge parks it immediately (see MessageErrorIT).
        "omb.routes[0].target.queue=omb.dli.missing",
        "omb.routes[0].redelivery.max-redeliveries=2",
        "omb.routes[0].redelivery.initial-delay=50ms",
        "omb.routes[0].dead-letter.type=rabbitmq",
        "omb.routes[0].dead-letter.queue=omb.dli.dlq",
        "omb.routes[1].id=dli-mq",
        "omb.routes[1].source.type=rabbitmq",
        "omb.routes[1].source.queue=omb.dli.mq.in",
        "omb.routes[1].target.type=rabbitmq",
        "omb.routes[1].target.queue=omb.dli.missing",
        "omb.routes[1].redelivery.max-redeliveries=1",
        "omb.routes[1].redelivery.initial-delay=50ms",
        "omb.routes[1].dead-letter.type=ibmmq",
        "omb.routes[1].dead-letter.queue=DEV.OMB.DLQINFO"
})
@DirtiesContext
class DeadLetterDetailsIT {

    private static BrokerClient brokers;

    @LocalManagementPort
    int managementPort;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        for (String queue : new String[] {"omb.dli.in", "omb.dli.mq.in", "omb.dli.out", "omb.dli.dlq"}) {
            brokers.declareRabbitQueue(queue);
        }
        brokers.drainMq("DEV.OMB.DLQINFO");
    }

    @AfterAll
    static void cleanUp() {
        for (String queue : new String[] {"omb.dli.in", "omb.dli.mq.in", "omb.dli.out", "omb.dli.dlq"}) {
            brokers.deleteRabbitQueue(queue);
        }
        brokers.close();
    }

    @Test
    void rabbitMqDeadLetterCarriesFailureDetailsAndIsCounted() {
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() ->
                assertThat(prometheus()).containsPattern("omb_dead_letters_total\\{[^}]*route=\"dli-rabbit\"[^}]*\\} 0\\.0"));
        Instant before = Instant.now();

        brokers.publishToRabbit("omb.dli.in", "bad");

        ReceivedMessage parked = brokers.receiveFromRabbitWithHeaders("omb.dli.dlq", 10_000);
        assertThat(parked).isNotNull();
        assertThat(parked.body()).isEqualTo("bad");
        assertThat(parked.headers())
                .containsEntry("ombDeadLetterRoute", "dli-rabbit")
                .containsEntry("ombDeadLetterSource", "rabbitmq:omb.dli.in")
                .containsEntry("ombDeadLetterAttempts", "3")
                .containsEntry("ombDeadLetterKind", "retries-exhausted");
        assertThat((String) parked.headers().get("ombDeadLetterReason")).contains("unroutable");
        assertThat(Instant.parse((String) parked.headers().get("ombDeadLetterFailedAt")))
                .isBetween(before, Instant.now());

        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(prometheus()).containsPattern("omb_dead_letters_total\\{[^}]*route=\"dli-rabbit\"[^}]*\\} 1\\.0"));
    }

    @Test
    void ibmMqDeadLetterCarriesFailureDetailsAsMessageProperties() {
        brokers.publishToRabbit("omb.dli.mq.in", "oops");

        ReceivedMessage parked = brokers.receiveFromMqWithProperties("DEV.OMB.DLQINFO", 10_000);
        assertThat(parked).isNotNull();
        assertThat(parked.body()).isEqualTo("oops");
        assertThat(parked.headers())
                .containsEntry("ombDeadLetterRoute", "dli-mq")
                .containsEntry("ombDeadLetterSource", "rabbitmq:omb.dli.mq.in")
                .containsEntry("ombDeadLetterAttempts", "2")
                .containsEntry("ombDeadLetterKind", "retries-exhausted");
        assertThat((String) parked.headers().get("ombDeadLetterReason")).contains("unroutable");
    }

    private String prometheus() {
        return RestClient.create("http://localhost:" + managementPort).get().uri("/actuator/prometheus")
                .retrieve().body(String.class);
    }
}
