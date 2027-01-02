package io.github.tokitaari.omb.deadletter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import io.github.tokitaari.omb.bridge.DeadLetterDetails;
import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Two routes park their dead letters in the same RabbitMQ queue, and two other routes in the same
 * IBM MQ queue. Each route lists, resends, deletes and expires only its own dead letters. The
 * bridge does not touch messages that belong to none of the sharing routes. It counts them.
 * See docs/testing/test-catalog.md (T-98 to T-100).
 */
@SpringBootTest(properties = {
        // RabbitMQ: both routes fail (missing target queues) and share omb.sh.dlq; b keeps them 1 s.
        "omb.routes[0].id=sh-rabbit-a",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.sh.a.in",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.sh.a.out",
        "omb.routes[0].redelivery.max-redeliveries=0",
        "omb.routes[0].dead-letter.type=rabbitmq",
        "omb.routes[0].dead-letter.queue=omb.sh.dlq",
        "omb.routes[1].id=sh-rabbit-b",
        "omb.routes[1].source.type=rabbitmq",
        "omb.routes[1].source.queue=omb.sh.b.in",
        "omb.routes[1].target.type=rabbitmq",
        "omb.routes[1].target.queue=omb.sh.b.out",
        "omb.routes[1].redelivery.max-redeliveries=0",
        "omb.routes[1].dead-letter.type=rabbitmq",
        "omb.routes[1].dead-letter.queue=omb.sh.dlq",
        "omb.routes[1].dead-letter.retention=1s",
        // IBM MQ: both routes share DEV.OMB.SH.DLQ.
        "omb.routes[2].id=sh-mq-a",
        "omb.routes[2].source.type=ibmmq",
        "omb.routes[2].source.queue=DEV.OMB.SH.A",
        "omb.routes[2].target.type=rabbitmq",
        "omb.routes[2].target.queue=omb.sh.mqa.out",
        "omb.routes[2].redelivery.max-redeliveries=0",
        "omb.routes[2].dead-letter.type=ibmmq",
        "omb.routes[2].dead-letter.queue=DEV.OMB.SH.DLQ",
        "omb.routes[3].id=sh-mq-b",
        "omb.routes[3].source.type=ibmmq",
        "omb.routes[3].source.queue=DEV.OMB.SH.B",
        "omb.routes[3].target.type=rabbitmq",
        "omb.routes[3].target.queue=omb.sh.mqb.out",
        "omb.routes[3].redelivery.max-redeliveries=0",
        "omb.routes[3].dead-letter.type=ibmmq",
        "omb.routes[3].dead-letter.queue=DEV.OMB.SH.DLQ",
        // Its own queue: nothing is filtered, messages without a route are listed as before.
        "omb.routes[4].id=sh-own",
        "omb.routes[4].source.type=rabbitmq",
        "omb.routes[4].source.queue=omb.sh.own.in",
        "omb.routes[4].target.type=rabbitmq",
        "omb.routes[4].target.queue=omb.sh.own.out",
        "omb.routes[4].redelivery.max-redeliveries=0",
        "omb.routes[4].dead-letter.type=rabbitmq",
        "omb.routes[4].dead-letter.queue=omb.sh.own.dlq"
})
@AutoConfigureMockMvc
@DirtiesContext
class SharedDeadLetterIT {

    private static final List<String> RABBIT_QUEUES = List.of("omb.sh.a.in", "omb.sh.b.in", "omb.sh.dlq",
            "omb.sh.own.in", "omb.sh.own.dlq");
    private static final List<String> MISSING_QUEUES = List.of("omb.sh.a.out", "omb.sh.b.out", "omb.sh.mqa.out",
            "omb.sh.mqb.out", "omb.sh.own.out");

    private static BrokerClient brokers;

    @Autowired
    DeadLetterService deadLetters;

    @Autowired
    DeadLetterRetention retention;

    @Autowired
    MockMvc mvc;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        RABBIT_QUEUES.forEach(brokers::declareRabbitQueue);
        MISSING_QUEUES.forEach(brokers::deleteRabbitQueue);
        List.of("DEV.OMB.SH.A", "DEV.OMB.SH.B", "DEV.OMB.SH.DLQ").forEach(brokers::drainMq);
    }

    @AfterAll
    static void cleanUp() {
        RABBIT_QUEUES.forEach(brokers::deleteRabbitQueue);
        MISSING_QUEUES.forEach(brokers::deleteRabbitQueue);
        brokers.close();
    }

    @Test
    void routesSharingARabbitMqQueueOnlyTouchTheirOwnDeadLetters() {
        // Not from a route of this bridge: no route at all, and a route that no longer exists.
        brokers.publishToRabbit("omb.sh.dlq", "put there by hand");
        brokers.publishToRabbitWithHeaders("omb.sh.dlq", "from a removed route",
                Map.of(DeadLetterDetails.ROUTE, "sh-removed", DeadLetterDetails.ID, "removed-1"));
        brokers.publishToRabbit("omb.sh.b.in", "b1");
        await().atMost(Duration.ofSeconds(20)).until(() -> deadLetters.list("sh-rabbit-b", 10).size() == 1);
        brokers.publishToRabbit("omb.sh.a.in", "a1");
        brokers.publishToRabbit("omb.sh.b.in", "b2");

        await().atMost(Duration.ofSeconds(20)).until(() -> deadLetters.list("sh-rabbit-a", 10).size() == 1
                && deadLetters.list("sh-rabbit-b", 10).size() == 2);
        List<DeadLetter> a = deadLetters.list("sh-rabbit-a", 10);
        List<DeadLetter> b = deadLetters.list("sh-rabbit-b", 10);
        assertThat(a).extracting(DeadLetter::bodyText).containsExactly("a1");
        assertThat(b).extracting(DeadLetter::bodyText).containsExactly("b1", "b2");
        // The limit counts the route's own dead letters, not the messages before them.
        assertThat(deadLetters.list("sh-rabbit-b", 1)).extracting(DeadLetter::bodyText).containsExactly("b1");
        assertThat(deadLetters.sharedWith("sh-rabbit-a")).containsExactly("sh-rabbit-b");
        assertThat(deadLetters.unassigned("sh-rabbit-a")).isEqualTo(2);

        // Another route's dead letter cannot be resent or deleted through this route.
        assertThatThrownBy(() -> deadLetters.resend("sh-rabbit-a", b.get(0).id(), "test"))
                .isInstanceOf(DeadLetterNotFoundException.class);
        assertThatThrownBy(() -> deadLetters.delete("sh-rabbit-a", b.get(1).id(), "test"))
                .isInstanceOf(DeadLetterNotFoundException.class);
        assertThatThrownBy(() -> deadLetters.delete("sh-rabbit-a", "removed-1", "test"))
                .isInstanceOf(DeadLetterNotFoundException.class);
        assertThat(deadLetters.list("sh-rabbit-b", 10)).hasSize(2);

        // Resent to its own source only.
        brokers.declareRabbitQueue("omb.sh.a.out");
        deadLetters.resend("sh-rabbit-a", a.get(0).id(), "test");
        assertThat(brokers.receiveFromRabbit("omb.sh.a.out", 2, 5_000)).containsExactly("a1");
        assertThat(deadLetters.list("sh-rabbit-a", 10)).isEmpty();
        assertThat(deadLetters.list("sh-rabbit-b", 10)).extracting(DeadLetter::bodyText).containsExactly("b1", "b2");

        // The retention of b (1 s) deletes only the dead letters of b. a keeps its own (none left).
        // The messages of no route stay in the queue.
        await().pollDelay(Duration.ofMillis(1_100)).atMost(Duration.ofSeconds(5)).until(() -> true);
        assertThat(retention.run()).containsExactly(Map.entry("sh-rabbit-b", 2));
        assertThat(deadLetters.list("sh-rabbit-b", 10)).isEmpty();
        assertThat(deadLetters.unassigned("sh-rabbit-b")).isEqualTo(2);
        assertThat(brokers.receiveFromRabbit("omb.sh.dlq", 3, 3_000))
                .containsExactly("put there by hand", "from a removed route");
    }

    @Test
    void routesSharingAnIbmMqQueueOnlyTouchTheirOwnDeadLettersAndThePageSaysSo() throws Exception {
        brokers.putToMq("DEV.OMB.SH.DLQ", "put there by hand");
        brokers.putToMq("DEV.OMB.SH.A", "mq-a1");
        brokers.putToMq("DEV.OMB.SH.B", "mq-b1");
        await().atMost(Duration.ofSeconds(20)).until(() -> deadLetters.list("sh-mq-a", 10).size() == 1
                && deadLetters.list("sh-mq-b", 10).size() == 1);
        DeadLetter a = deadLetters.list("sh-mq-a", 10).get(0);
        DeadLetter b = deadLetters.list("sh-mq-b", 10).get(0);
        assertThat(a.bodyText()).isEqualTo("mq-a1");
        assertThat(b.bodyText()).isEqualTo("mq-b1");
        assertThat(deadLetters.unassigned("sh-mq-a")).isEqualTo(1);

        String page = mvc.perform(get("/routes/sh-mq-a/dead-letters").with(user("olga").roles("OPERATOR")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(page).contains("mq-a1", "Shared with route", "sh-mq-b",
                "1 message in this queue belongs to none of these routes").doesNotContain("mq-b1");

        // Through the web UI as well, another route's dead letter is not found.
        mvc.perform(post("/routes/sh-mq-a/dead-letters/delete?id={id}", b.id())
                        .with(csrf()).with(user("olga").roles("OPERATOR")))
                .andExpect(status().is3xxRedirection());
        assertThat(deadLetters.list("sh-mq-b", 10)).hasSize(1);

        brokers.declareRabbitQueue("omb.sh.mqb.out");
        deadLetters.resend("sh-mq-b", b.id(), "test");
        assertThat(brokers.receiveFromRabbit("omb.sh.mqb.out", 2, 10_000)).containsExactly("mq-b1");
        deadLetters.delete("sh-mq-a", a.id(), "test");
        assertThat(deadLetters.list("sh-mq-a", 10)).isEmpty();
        assertThat(deadLetters.list("sh-mq-b", 10)).isEmpty();
        assertThat(deadLetters.expire("sh-mq-a", Instant.now().plusSeconds(3600))).isZero();
        assertThat(brokers.receiveFromMq("DEV.OMB.SH.DLQ", 2, 3_000)).containsExactly("put there by hand");
    }

    @Test
    void aRouteWithItsOwnQueueStillListsMessagesWithoutRoute() throws Exception {
        brokers.publishToRabbit("omb.sh.own.dlq", "put there by hand");

        await().atMost(Duration.ofSeconds(5)).until(() -> deadLetters.list("sh-own", 10).size() == 1);
        assertThat(deadLetters.list("sh-own", 10)).extracting(DeadLetter::bodyText).containsExactly("put there by hand");
        assertThat(deadLetters.sharedWith("sh-own")).isEmpty();
        assertThat(deadLetters.unassigned("sh-own")).isZero();
        String page = mvc.perform(get("/routes/sh-own/dead-letters").with(user("olga").roles("OPERATOR")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(page).doesNotContain("Shared with route", "belongs to none");
    }
}
