package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.apache.camel.CamelContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The bridge parks a message that fails because of itself after one attempt, with no change. The
 * next message of the route gets through. The bridge retries failures of the surroundings as
 * configured. See docs/testing/test-catalog.md (T-104 to T-107).
 */
@SpringBootTest(properties = {
        // Transform fails for bodies shorter than 5 characters; retries forever, but has a dead-letter queue.
        "omb.routes[0].id=me-transform",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.me.t.in",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.me.t.out",
        "omb.routes[0].transform=$simple{body.substring(5)}",
        "omb.routes[0].dead-letter.type=rabbitmq",
        "omb.routes[0].dead-letter.queue=omb.me.t.dlq",
        // SMB file name from a header; the bridge refuses a colon. Retries take 10 s or more.
        "omb.routes[1].id=me-smb",
        "omb.routes[1].source.type=rabbitmq",
        "omb.routes[1].source.queue=omb.me.s.in",
        "omb.routes[1].target.type=smb",
        "omb.routes[1].target.connection=test",
        "omb.routes[1].target.directory=me-out",
        "omb.routes[1].target.file-name=$simple{header.name}",
        "omb.routes[1].redelivery.max-redeliveries=5",
        "omb.routes[1].redelivery.initial-delay=10s",
        "omb.routes[1].dead-letter.type=rabbitmq",
        "omb.routes[1].dead-letter.queue=omb.me.s.dlq",
        // IBM MQ queue that takes at most 1000 bytes.
        "omb.routes[2].id=me-mq",
        "omb.routes[2].source.type=rabbitmq",
        "omb.routes[2].source.queue=omb.me.m.in",
        "omb.routes[2].target.type=ibmmq",
        "omb.routes[2].target.queue=DEV.OMB.ME.SMALL",
        "omb.routes[2].redelivery.max-redeliveries=5",
        "omb.routes[2].redelivery.initial-delay=10s",
        "omb.routes[2].dead-letter.type=rabbitmq",
        "omb.routes[2].dead-letter.queue=omb.me.m.dlq",
        // Missing target queue, usually retried. This route parks the message immediately by its own setting.
        "omb.routes[3].id=me-own",
        "omb.routes[3].source.type=rabbitmq",
        "omb.routes[3].source.queue=omb.me.o.in",
        "omb.routes[3].target.type=rabbitmq",
        "omb.routes[3].target.queue=omb.me.o.missing",
        "omb.routes[3].redelivery.max-redeliveries=5",
        "omb.routes[3].redelivery.initial-delay=10s",
        "omb.routes[3].redelivery.dead-letter-immediately-on[0]="
                + "io.github.tokitaari.omb.bridge.ReliableRabbitSender$RabbitDeliveryException",
        "omb.routes[3].dead-letter.type=rabbitmq",
        "omb.routes[3].dead-letter.queue=omb.me.o.dlq",
        // The same failure without that choice is retried.
        "omb.routes[4].id=me-outage",
        "omb.routes[4].source.type=rabbitmq",
        "omb.routes[4].source.queue=omb.me.x.in",
        "omb.routes[4].target.type=rabbitmq",
        "omb.routes[4].target.queue=omb.me.x.missing",
        "omb.routes[4].redelivery.max-redeliveries=2",
        "omb.routes[4].redelivery.initial-delay=100ms",
        "omb.routes[4].dead-letter.type=rabbitmq",
        "omb.routes[4].dead-letter.queue=omb.me.x.dlq",
        // No dead-letter queue: the message error is retried and the log says what to do.
        "omb.routes[5].id=me-no-dlq",
        "omb.routes[5].source.type=rabbitmq",
        "omb.routes[5].source.queue=omb.me.n.in",
        "omb.routes[5].target.type=rabbitmq",
        "omb.routes[5].target.queue=omb.me.n.out",
        "omb.routes[5].transform=$simple{body.substring(5)}",
        "omb.routes[5].redelivery.initial-delay=200ms",
        "omb.routes[5].redelivery.max-delay=200ms"
})
@AutoConfigureMockMvc
@DirtiesContext
@ExtendWith(OutputCaptureExtension.class)
class MessageErrorIT {

    private static final List<String> QUEUES = List.of("omb.me.t.in", "omb.me.t.out", "omb.me.t.dlq",
            "omb.me.s.in", "omb.me.s.dlq", "omb.me.m.in", "omb.me.m.dlq", "omb.me.o.in", "omb.me.o.dlq",
            "omb.me.x.in", "omb.me.x.dlq", "omb.me.n.in", "omb.me.n.out");

    private static BrokerClient brokers;

    @Autowired
    MockMvc mvc;

    @Autowired
    CamelContext camel;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        TestInfrastructure.runMqsc("DEFINE QLOCAL(DEV.OMB.ME.SMALL) MAXMSGL(1000) REPLACE");
        brokers = new BrokerClient();
        QUEUES.forEach(brokers::declareRabbitQueue);
        brokers.drainMq("DEV.OMB.ME.SMALL");
    }

    @AfterAll
    static void cleanUp() {
        QUEUES.forEach(brokers::deleteRabbitQueue);
        brokers.close();
    }

    @Test
    void aFailingTransformParksTheOriginalMessageAtOnceAndTheNextOneGetsThrough() throws Exception {
        brokers.publishToRabbit("omb.me.t.in", "abc");
        brokers.publishToRabbit("omb.me.t.in", "1234567");

        // Although the route retries forever, the next message arrives soon after.
        assertThat(brokers.receiveFromRabbit("omb.me.t.out", 1, 10_000)).containsExactly("67");
        BrokerClient.ReceivedMessage parked = brokers.receiveFromRabbitWithHeaders("omb.me.t.dlq", 5_000);
        assertThat(parked).isNotNull();
        assertThat(parked.body()).as("parked as it arrived, before the transform").isEqualTo("abc");
        assertThat(parked.headers()).containsEntry("ombDeadLetterAttempts", "1")
                .containsEntry("ombDeadLetterKind", "message-error")
                .containsEntry("ombDeadLetterRoute", "me-transform");
        assertThat(parked.headers().get("ombDeadLetterReason").toString()).contains("transform");
    }

    @Test
    void aFileNameSmbRefusesIsParkedWithoutWaitingForRetries() {
        long start = System.nanoTime();
        brokers.publishToRabbitWithHeaders("omb.me.s.in", "bad name", Map.of("name", "bad:name.txt"));
        brokers.publishToRabbitWithHeaders("omb.me.s.in", "good name", Map.of("name", "good-name.txt"));

        await().atMost(Duration.ofSeconds(8)).untilAsserted(() ->
                assertThat(brokers.listSmbFiles("me-out")).contains("good-name.txt"));
        BrokerClient.ReceivedMessage parked = brokers.receiveFromRabbitWithHeaders("omb.me.s.dlq", 5_000);
        assertThat(parked.body()).isEqualTo("bad name");
        assertThat(parked.headers()).containsEntry("ombDeadLetterAttempts", "1")
                .containsEntry("ombDeadLetterKind", "message-error");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).as("first retry would wait 10 s")
                .isLessThan(Duration.ofSeconds(10));
    }

    @Test
    void aMessageTooLargeForTheIbmMqQueueIsParkedAtOnce() {
        brokers.publishToRabbit("omb.me.m.in", "x".repeat(2_000));
        brokers.publishToRabbit("omb.me.m.in", "small");

        assertThat(brokers.receiveFromMq("DEV.OMB.ME.SMALL", 1, 8_000)).containsExactly("small");
        BrokerClient.ReceivedMessage parked = brokers.receiveFromRabbitWithHeaders("omb.me.m.dlq", 5_000);
        assertThat(parked.body()).hasSize(2_000);
        assertThat(parked.headers()).containsEntry("ombDeadLetterAttempts", "1")
                .containsEntry("ombDeadLetterKind", "message-error");
        assertThat(parked.headers().get("ombDeadLetterReason").toString()).contains("2030");
    }

    @Test
    void ownErrorClassesAreParkedAtOnceAndOtherFailuresStillRetried() throws Exception {
        long start = System.nanoTime();
        brokers.publishToRabbit("omb.me.o.in", "own choice");
        brokers.publishToRabbit("omb.me.x.in", "outage");

        BrokerClient.ReceivedMessage own = brokers.receiveFromRabbitWithHeaders("omb.me.o.dlq", 8_000);
        assertThat(own.headers()).containsEntry("ombDeadLetterAttempts", "1")
                .containsEntry("ombDeadLetterKind", "message-error");
        assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));

        BrokerClient.ReceivedMessage outage = brokers.receiveFromRabbitWithHeaders("omb.me.x.dlq", 8_000);
        assertThat(outage.headers()).containsEntry("ombDeadLetterAttempts", "3")
                .containsEntry("ombDeadLetterKind", "retries-exhausted");
    }

    @Test
    void withoutDeadLetterQueueAMessageErrorIsRetriedAndTheLogSaysSo(CapturedOutput output) throws Exception {
        brokers.publishToRabbit("omb.me.n.in", "abc");

        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertThat(output.getOut())
                .contains("Route me-no-dlq: the message itself causes this failure, so retrying will not help;"
                        + " give the route a dead-letter endpoint"));
        // Still being retried: the message is in flight and was not delivered.
        await().pollDelay(Duration.ofSeconds(1)).atMost(Duration.ofSeconds(5))
                .until(() -> camel.getInflightRepository().size("me-no-dlq") == 1);
        assertThat(output.getOut()).containsOnlyOnce("Route me-no-dlq: the message itself causes this failure");
        camel.getRouteController().stopRoute("me-no-dlq");
        assertThat(brokers.receiveFromRabbit("omb.me.n.out", 1, 500)).isEmpty();
    }

    @Test
    void theDeadLetterPageShowsTheKind() throws Exception {
        brokers.publishToRabbit("omb.me.t.in", "xy");
        await().atMost(Duration.ofSeconds(10)).until(() -> mvc.perform(
                        get("/routes/me-transform/dead-letters").with(user("olga").roles("OPERATOR")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString().contains("xy"));

        String page = mvc.perform(get("/routes/me-transform/dead-letters").with(user("olga").roles("OPERATOR")))
                .andReturn().getResponse().getContentAsString();
        assertThat(page).contains("Message error, not retried");
        // Leave the dead-letter queue empty for the other test of this route.
        assertThat(brokers.receiveFromRabbit("omb.me.t.dlq", 1, 5_000)).containsExactly("xy");
    }
}
