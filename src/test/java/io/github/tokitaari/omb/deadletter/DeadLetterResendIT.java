package io.github.tokitaari.omb.deadletter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;

import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * For each kind of dead-letter endpoint: you can list dead letters without removal, and delete them.
 * When the cause is corrected, you can send them back to the source of the route.
 * See docs/testing/test-catalog.md (T-35 to T-38).
 */
@SpringBootTest(properties = {
        // RabbitMQ dead letters; the target queue omb.rs1.out is missing at first.
        "omb.routes[0].id=rs-rabbit",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.rs1.in",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.rs1.out",
        "omb.routes[0].redelivery.max-redeliveries=1",
        "omb.routes[0].redelivery.initial-delay=50ms",
        "omb.routes[0].dead-letter.type=rabbitmq",
        "omb.routes[0].dead-letter.queue=omb.rs1.dlq",
        // IBM MQ dead letters.
        "omb.routes[1].id=rs-mq",
        "omb.routes[1].source.type=ibmmq",
        "omb.routes[1].source.queue=DEV.OMB.RS.IN",
        "omb.routes[1].target.type=rabbitmq",
        "omb.routes[1].target.queue=omb.rs2.out",
        "omb.routes[1].redelivery.max-redeliveries=1",
        "omb.routes[1].redelivery.initial-delay=50ms",
        "omb.routes[1].dead-letter.type=ibmmq",
        "omb.routes[1].dead-letter.queue=DEV.OMB.RS.DLQ",
        // SMB dead letters.
        "omb.routes[2].id=rs-smb",
        "omb.routes[2].source.type=smb",
        "omb.routes[2].source.connection=test",
        "omb.routes[2].source.directory=rs-in",
        "omb.routes[2].target.type=rabbitmq",
        "omb.routes[2].target.queue=omb.rs3.out",
        "omb.routes[2].redelivery.max-redeliveries=1",
        "omb.routes[2].redelivery.initial-delay=50ms",
        "omb.routes[2].dead-letter.type=smb",
        "omb.routes[2].dead-letter.connection=test",
        "omb.routes[2].dead-letter.directory=rs-dlq"
})
@DirtiesContext
class DeadLetterResendIT {

    private static BrokerClient brokers;

    @Autowired
    DeadLetterService deadLetters;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.rs1.in");
        brokers.declareRabbitQueue("omb.rs1.dlq");
        brokers.drainMq("DEV.OMB.RS.IN");
        brokers.drainMq("DEV.OMB.RS.DLQ");
        for (String queue : new String[] {"omb.rs1.out", "omb.rs2.out", "omb.rs3.out"}) {
            brokers.deleteRabbitQueue(queue);
        }
    }

    @AfterAll
    static void cleanUp() {
        for (String queue : new String[] {"omb.rs1.in", "omb.rs1.dlq", "omb.rs1.out", "omb.rs2.out", "omb.rs3.out"}) {
            brokers.deleteRabbitQueue(queue);
        }
        brokers.close();
    }

    @Test
    void rabbitMqDeadLettersAreListedResentAndDeleted() {
        brokers.publishToRabbit("omb.rs1.in", "first");
        brokers.publishToRabbit("omb.rs1.in", "second");

        List<DeadLetter> parked = awaitDeadLetters("rs-rabbit", 2);
        // Listing does not remove anything and keeps the order.
        assertThat(deadLetters.list("rs-rabbit", 10)).extracting(DeadLetter::id)
                .containsExactlyElementsOf(parked.stream().map(DeadLetter::id).toList());
        assertThat(parked).extracting(DeadLetter::bodyText).containsExactly("first", "second");
        assertThat(parked.get(0).headers()).containsEntry("ombDeadLetterRoute", "rs-rabbit")
                .containsKey("ombDeadLetterReason");

        brokers.declareRabbitQueue("omb.rs1.out");
        deadLetters.resend("rs-rabbit", parked.get(0).id(), "test");
        deadLetters.delete("rs-rabbit", parked.get(1).id(), "test");

        assertThat(brokers.receiveFromRabbit("omb.rs1.out", 2, 5_000)).containsExactly("first");
        assertThat(deadLetters.list("rs-rabbit", 10)).isEmpty();
        assertThatThrownBy(() -> deadLetters.resend("rs-rabbit", parked.get(1).id(), "test"))
                .isInstanceOf(DeadLetterNotFoundException.class);
    }

    @Test
    void ibmMqDeadLetterIsResentToTheSourceQueue() {
        brokers.putToMq("DEV.OMB.RS.IN", "from mq");

        List<DeadLetter> parked = awaitDeadLetters("rs-mq", 1);
        assertThat(parked.get(0).bodyText()).isEqualTo("from mq");
        assertThat(parked.get(0).headers()).containsEntry("ombDeadLetterSource", "ibmmq:DEV.OMB.RS.IN");

        brokers.declareRabbitQueue("omb.rs2.out");
        deadLetters.resend("rs-mq", parked.get(0).id(), "test");

        assertThat(brokers.receiveFromRabbit("omb.rs2.out", 1, 10_000)).containsExactly("from mq");
        assertThat(deadLetters.list("rs-mq", 10)).isEmpty();
    }

    @Test
    void smbDeadLetterFileIsResentToTheSourceDirectoryUnderItsName() {
        brokers.writeSmbFile("rs-in", "order-1.txt", "file content");

        List<DeadLetter> parked = awaitDeadLetters("rs-smb", 1);
        assertThat(parked.get(0).id()).isEqualTo("order-1.txt");
        assertThat(parked.get(0).bodyText()).isEqualTo("file content");

        brokers.declareRabbitQueue("omb.rs3.out");
        deadLetters.resend("rs-smb", "order-1.txt", "test");

        assertThat(brokers.receiveFromRabbit("omb.rs3.out", 1, 15_000)).containsExactly("file content");
        assertThat(deadLetters.list("rs-smb", 10)).isEmpty();
        await().atMost(Duration.ofSeconds(5)).untilAsserted(() ->
                assertThat(brokers.listDoneFiles("rs-in")).anyMatch(path -> path.startsWith(java.time.LocalDate.now() + "/")
                        && path.endsWith("/order-1.txt")));
    }

    @Test
    void unknownRoutesAndRoutesWithoutDeadLetterAreRejected() {
        assertThatThrownBy(() -> deadLetters.list("nope", 10)).isInstanceOf(DeadLetterNotFoundException.class);
        assertThatThrownBy(() -> deadLetters.resend("rs-smb", "../etc/passwd", "test"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private List<DeadLetter> awaitDeadLetters(String route, int count) {
        await().atMost(Duration.ofSeconds(20)).until(() -> deadLetters.list(route, 10).size() == count);
        return deadLetters.list(route, 10);
    }
}
