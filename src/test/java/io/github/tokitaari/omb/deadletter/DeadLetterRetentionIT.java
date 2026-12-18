package io.github.tokitaari.omb.deadletter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.TestInfrastructure;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Dead letters older than the route's retention are deleted on RabbitMQ, IBM MQ and SMB; newer
 * ones and those of routes without retention stay. See docs/testing/test-catalog.md (T-74).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=rt-rabbit",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.rt1.in",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.rt.missing",
        "omb.routes[0].redelivery.max-redeliveries=0",
        "omb.routes[0].dead-letter.type=rabbitmq",
        "omb.routes[0].dead-letter.queue=omb.rt1.dlq",
        "omb.routes[0].dead-letter.retention=3s",

        "omb.routes[1].id=rt-mq",
        "omb.routes[1].source.type=rabbitmq",
        "omb.routes[1].source.queue=omb.rt2.in",
        "omb.routes[1].target.type=rabbitmq",
        "omb.routes[1].target.queue=omb.rt.missing",
        "omb.routes[1].redelivery.max-redeliveries=0",
        "omb.routes[1].dead-letter.type=ibmmq",
        "omb.routes[1].dead-letter.queue=DEV.OMB.RT.DLQ",
        "omb.routes[1].dead-letter.retention=3s",

        "omb.routes[2].id=rt-smb",
        "omb.routes[2].source.type=rabbitmq",
        "omb.routes[2].source.queue=omb.rt3.in",
        "omb.routes[2].target.type=rabbitmq",
        "omb.routes[2].target.queue=omb.rt.missing",
        "omb.routes[2].redelivery.max-redeliveries=0",
        "omb.routes[2].dead-letter.type=smb",
        "omb.routes[2].dead-letter.connection=test",
        "omb.routes[2].dead-letter.directory=rt-dlq",
        "omb.routes[2].dead-letter.retention=3s",

        "omb.routes[3].id=rt-keep",
        "omb.routes[3].source.type=rabbitmq",
        "omb.routes[3].source.queue=omb.rt4.in",
        "omb.routes[3].target.type=rabbitmq",
        "omb.routes[3].target.queue=omb.rt.missing",
        "omb.routes[3].redelivery.max-redeliveries=0",
        "omb.routes[3].dead-letter.type=rabbitmq",
        "omb.routes[3].dead-letter.queue=omb.rt4.dlq",

        // The test runs the check itself.
        "omb.dead-letter-retention.interval=1h"
})
@AutoConfigureMockMvc
@DirtiesContext
class DeadLetterRetentionIT {

    private static final List<String> QUEUES = List.of("omb.rt1.in", "omb.rt1.dlq", "omb.rt2.in", "omb.rt3.in",
            "omb.rt4.in", "omb.rt4.dlq");
    private static final List<String> ROUTES = List.of("rt-rabbit", "rt-mq", "rt-smb", "rt-keep");

    private static BrokerClient brokers;

    @Autowired
    DeadLetterService deadLetters;

    @Autowired
    DeadLetterRetention retention;

    @Autowired
    MeterRegistry meters;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MockMvc mvc;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        QUEUES.forEach(brokers::declareRabbitQueue);
        brokers.drainMq("DEV.OMB.RT.DLQ");
    }

    @AfterAll
    static void cleanUp() {
        QUEUES.forEach(brokers::deleteRabbitQueue);
        brokers.close();
    }

    private void park(String body) {
        for (int i = 1; i <= ROUTES.size(); i++) {
            brokers.publishToRabbit("omb.rt" + i + ".in", body);
        }
    }

    private List<String> bodies(String route) {
        return deadLetters.list(route, 100).stream().map(DeadLetter::bodyText).toList();
    }

    @Test
    void deletesOnlyDeadLettersOlderThanTheRetention() throws Exception {
        park("old");
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                ROUTES.forEach(route -> assertThat(bodies(route)).containsExactly("old")));
        Thread.sleep(3_500);
        park("new");
        await().atMost(Duration.ofSeconds(20)).untilAsserted(() ->
                ROUTES.forEach(route -> assertThat(bodies(route)).hasSize(2)));

        Map<String, Integer> expired = retention.run();

        assertThat(expired).containsExactlyInAnyOrderEntriesOf(Map.of("rt-rabbit", 1, "rt-mq", 1, "rt-smb", 1));
        assertThat(bodies("rt-rabbit")).containsExactly("new");
        assertThat(bodies("rt-mq")).containsExactly("new");
        assertThat(bodies("rt-smb")).containsExactly("new");
        assertThat(bodies("rt-keep")).containsExactly("old", "new");

        assertThat(meters.get("omb.dead.letters.expired").tag("route", "rt-mq").counter().count()).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT route_id FROM OMB_AUDIT_LOG WHERE action = 'dead-letter.expire' "
                + "AND username = 'system' AND detail LIKE '1 dead letter%'", String.class))
                .containsExactlyInAnyOrder("rt-rabbit", "rt-mq", "rt-smb");

        assertThat(retention.run()).isEmpty();

        String page = mvc.perform(get("/routes/rt-rabbit/dead-letters").with(user("olga").roles("OPERATOR")))
                .andReturn().getResponse().getContentAsString();
        assertThat(page).contains("deletes dead letters <strong>3s</strong> after", "Expires ");
    }
}
