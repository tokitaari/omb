package io.github.tokitaari.omb.history;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import io.github.tokitaari.omb.deadletter.DeadLetterService;
import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.TestInfrastructure;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The bridge records what occurs to each message, for IBM MQ, RabbitMQ and SMB as source and as
 * target. The records contain no part of the message. See docs/testing/test-catalog.md (T-362 to T-366).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=hist-mq",
        "omb.routes[0].source.type=ibmmq",
        "omb.routes[0].source.queue=DEV.OMB.HI.IN",
        "omb.routes[0].filter=${body} startsWith 'keep'",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.hist.out",
        "omb.routes[1].id=hist-to-mq",
        "omb.routes[1].source.type=rabbitmq",
        "omb.routes[1].source.queue=omb.hist.to-mq",
        "omb.routes[1].target.type=ibmmq",
        "omb.routes[1].target.queue=DEV.OMB.HI.OUT",
        "omb.routes[2].id=hist-to-smb",
        "omb.routes[2].source.type=rabbitmq",
        "omb.routes[2].source.queue=omb.hist.to-smb",
        "omb.routes[2].target.type=smb",
        "omb.routes[2].target.connection=test",
        "omb.routes[2].target.directory=hist-out",
        "omb.routes[2].target.file-name=order-7.txt",
        "omb.routes[3].id=hist-smb",
        "omb.routes[3].source.type=smb",
        "omb.routes[3].source.connection=test",
        "omb.routes[3].source.directory=hist-in",
        "omb.routes[3].target.type=rabbitmq",
        "omb.routes[3].target.queue=omb.hist.out",
        "omb.routes[4].id=hist-missing",
        "omb.routes[4].source.type=rabbitmq",
        "omb.routes[4].source.queue=omb.hist.bad",
        "omb.routes[4].target.type=rabbitmq",
        "omb.routes[4].target.queue=omb.hist.missing",
        "omb.routes[4].redelivery.max-redeliveries=2",
        "omb.routes[4].redelivery.initial-delay=50ms",
        "omb.routes[4].dead-letter.type=rabbitmq",
        "omb.routes[4].dead-letter.queue=omb.hist.dlq",
        // The error text of this transform contains the message body.
        "omb.routes[5].id=hist-secret",
        "omb.routes[5].source.type=rabbitmq",
        "omb.routes[5].source.queue=omb.hist.secret",
        "omb.routes[5].transform=$simple{body.substring(100)}",
        "omb.routes[5].target.type=rabbitmq",
        "omb.routes[5].target.queue=omb.hist.out",
        "omb.routes[5].dead-letter.type=rabbitmq",
        "omb.routes[5].dead-letter.queue=omb.hist.secret-dlq",
        // The target is missing at first, and the bridge retries without a limit.
        "omb.routes[6].id=hist-waiting",
        "omb.routes[6].source.type=rabbitmq",
        "omb.routes[6].source.queue=omb.hist.waiting",
        "omb.routes[6].target.type=rabbitmq",
        "omb.routes[6].target.queue=omb.hist.late",
        "omb.routes[6].redelivery.initial-delay=100ms",
        "omb.routes[6].redelivery.max-delay=200ms"
})
@DirtiesContext
class MessageHistoryIT {

    private static final List<String> QUEUES = List.of("omb.hist.out", "omb.hist.to-mq", "omb.hist.to-smb",
            "omb.hist.bad", "omb.hist.dlq", "omb.hist.secret", "omb.hist.secret-dlq", "omb.hist.waiting");

    private static BrokerClient brokers;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    DeadLetterService deadLetters;

    @Autowired
    MeterRegistry meters;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        QUEUES.forEach(brokers::declareRabbitQueue);
        brokers.deleteRabbitQueue("omb.hist.late");
        brokers.drainMq("DEV.OMB.HI.OUT");
    }

    @AfterAll
    static void cleanUp() {
        QUEUES.forEach(brokers::deleteRabbitQueue);
        brokers.deleteRabbitQueue("omb.hist.late");
        brokers.close();
    }

    private List<Map<String, Object>> events(String routeId) {
        return jdbc.queryForList("SELECT * FROM OMB_MESSAGE_EVENT WHERE route_id = ? ORDER BY id", routeId);
    }

    private List<Map<String, Object>> awaitEvents(String routeId, String... types) {
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                assertThat(events(routeId)).extracting(e -> e.get("event")).containsExactly((Object[]) types));
        return events(routeId);
    }

    // T-362 IBM MQ to RabbitMQ with a filter
    @Test
    void ibmMqToRabbitMqAndFiltered() {
        Instant before = Instant.now().minusMillis(1);
        brokers.putToMq("DEV.OMB.HI.IN", "keep äö");
        brokers.putToMq("DEV.OMB.HI.IN", "drop");

        List<Map<String, Object>> events = awaitEvents("hist-mq", "received", "delivered", "received", "filtered");

        String id = (String) events.get(0).get("message_id");
        assertThat(id).startsWith("ID:");
        assertThat(events.get(0)).containsEntry("source", "ibmmq:DEV.OMB.HI.IN").containsEntry("size_bytes", 9L)
                .containsEntry("target", null).containsEntry("target_message_id", null);
        assertThat(((java.sql.Timestamp) events.get(0).get("at")).toInstant()).isBetween(before, Instant.now());
        assertThat(events.get(1)).containsEntry("message_id", id).containsEntry("target_message_id", id)
                .containsEntry("target", "rabbitmq:omb.hist.out").containsEntry("attempts", 1)
                .containsEntry("processing_id", events.get(0).get("processing_id"));
        assertThat(events.get(3)).containsEntry("target", null).containsEntry("target_message_id", null)
                .containsEntry("message_id", events.get(2).get("message_id"));
        assertThat(events.get(2).get("processing_id")).isNotEqualTo(events.get(0).get("processing_id"));
    }

    // T-362 RabbitMQ to IBM MQ: the new id at the target, and a duplicate
    @Test
    void rabbitMqToIbmMqAndDuplicate() {
        brokers.publishBytesToRabbit("omb.hist.to-mq", "one", "hist-id-1");
        brokers.publishBytesToRabbit("omb.hist.to-mq", "one again", "hist-id-1");

        List<Map<String, Object>> events = awaitEvents("hist-to-mq", "received", "delivered", "received", "duplicate");

        BrokerClient.ReceivedMessage delivered = brokers.receiveFromMqWithProperties("DEV.OMB.HI.OUT", 5_000);
        assertThat(delivered.body()).isEqualTo("one");
        assertThat(events).allSatisfy(e -> assertThat(e).containsEntry("message_id", "hist-id-1"));
        assertThat((String) events.get(1).get("target_message_id")).startsWith("ID:414d51");
        assertThat(events.get(1)).containsEntry("target", "ibmmq:DEV.OMB.HI.OUT");
        assertThat(events.get(3)).containsEntry("target", null).containsEntry("target_message_id", null);
    }

    // T-362 SMB as target and as source: the file names
    @Test
    void smbAsTargetAndAsSource() {
        String longName = "delivery-" + "x".repeat(150) + ".txt";
        brokers.publishBytesToRabbit("omb.hist.to-smb", "file content", "hist-id-2");
        brokers.writeSmbFile("hist-in", longName, "12345");

        List<Map<String, Object>> written = awaitEvents("hist-to-smb", "received", "delivered");
        List<Map<String, Object>> read = awaitEvents("hist-smb", "received", "delivered");

        assertThat(written.get(1)).containsEntry("target", "smb:test:hist-out")
                .containsEntry("target_message_id", "order-7.txt").containsEntry("message_id", "hist-id-2");
        // The duplicate check uses a hash for long names, but the history keeps the name.
        assertThat((String) read.get(0).get("message_id")).startsWith("file:" + longName + ":").endsWith(":5");
        assertThat(read.get(0)).containsEntry("size_bytes", 5L).containsEntry("source", "smb:test:hist-in");
        assertThat((String) read.get(1).get("target_message_id")).startsWith("sha256:");
    }

    // T-363 A dead letter with its attempts, and the later resend and delete with the user name
    @Test
    void deadLetterResendAndDelete() {
        brokers.publishBytesToRabbit("omb.hist.bad", "cannot be delivered", "hist-id-3");
        List<Map<String, Object>> events = awaitEvents("hist-missing", "received", "dead-lettered");
        String deadLetterId = (String) events.get(1).get("dead_letter_id");
        assertThat(events.get(1)).containsEntry("attempts", 3).containsEntry("message_id", "hist-id-3")
                .containsEntry("target", "rabbitmq:omb.hist.dlq").containsEntry("error", "RabbitDeliveryException");
        await().until(() -> deadLetters.list("hist-missing", 10).size() == 1);
        assertThat(deadLetters.list("hist-missing", 10).get(0).id()).isEqualTo(deadLetterId);

        deadLetters.resend("hist-missing", deadLetterId, "ada");

        await().atMost(Duration.ofSeconds(20)).until(() -> events("hist-missing").size() == 5);
        events = events("hist-missing");
        Map<String, Object> resent = events.stream().filter(e -> "resent".equals(e.get("event"))).findFirst().orElseThrow();
        assertThat(resent).containsEntry("username", "ada").containsEntry("message_id", "hist-id-3")
                .containsEntry("processing_id", events.get(0).get("processing_id"))
                .containsEntry("dead_letter_id", deadLetterId);
        // The resent message has a new id, and the record of the resend names it.
        Map<String, Object> secondRead = events.stream().filter(e -> "received".equals(e.get("event"))).skip(1)
                .findFirst().orElseThrow();
        assertThat(resent.get("target_message_id")).isNotNull().isEqualTo(secondRead.get("message_id"));

        await().until(() -> deadLetters.list("hist-missing", 10).size() == 1);
        deadLetters.delete("hist-missing", deadLetters.list("hist-missing", 10).get(0).id(), "otto");
        assertThat(events("hist-missing").get(5)).containsEntry("event", "deleted").containsEntry("username", "otto")
                .containsEntry("message_id", secondRead.get("message_id"));
    }

    // T-364 No body, header value or error text is in the history
    @Test
    void theHistoryHasNoMessageContent() {
        brokers.publishToRabbitWithHeaders("omb.hist.secret", "SECRET-IBAN-DE89", Map.of("customer", "SECRET-NAME"));

        List<Map<String, Object>> events = awaitEvents("hist-secret", "received", "dead-lettered");

        String reason = (String) brokers.receiveFromRabbitWithHeaders("omb.hist.secret-dlq", 5_000).headers()
                .get("ombDeadLetterReason");
        assertThat((String) events.get(1).get("error")).startsWith("MessageErrorException");
        assertThat(events.get(1)).containsEntry("attempts", 1);
        assertThat(events.toString()).doesNotContain("SECRET").doesNotContain(reason);
    }

    // T-365 A message that the bridge still tries to deliver has no result
    @Test
    void aWaitingMessageHasNoResultUntilTheTargetIsBack() throws InterruptedException {
        brokers.publishBytesToRabbit("omb.hist.waiting", "late", "hist-id-4");
        awaitEvents("hist-waiting", "received");
        Thread.sleep(1_000);
        assertThat(events("hist-waiting")).hasSize(1);

        brokers.declareRabbitQueue("omb.hist.late");

        List<Map<String, Object>> events = awaitEvents("hist-waiting", "received", "delivered");
        assertThat((Integer) events.get(1).get("attempts")).isGreaterThan(1);
    }

    // T-366 Expired dead letters are in the history, and no write failed
    @Test
    void expiredDeadLettersAreRecorded() {
        // This route has its own dead letter, so the test does not depend on the other tests.
        brokers.publishToRabbitWithHeaders("omb.hist.secret-dlq", "old", Map.of("ombDeadLetterId", "expired-1",
                "ombDeadLetterRoute", "hist-secret", "ombDeadLetterFailedAt", "2026-01-01T00:00:00Z"));
        await().until(() -> deadLetters.expire("hist-secret", Instant.parse("2026-02-01T00:00:00Z")) == 1);

        Map<String, Object> expired = jdbc.queryForMap(
                "SELECT * FROM OMB_MESSAGE_EVENT WHERE dead_letter_id = 'expired-1'");
        assertThat(expired).containsEntry("event", "expired").containsEntry("username", "system")
                .containsEntry("processing_id", "dead-letter:expired-1").containsEntry("message_id", null);
        assertThat(meters.get(MessageHistory.METRIC).counter().count()).isZero();
    }
}
