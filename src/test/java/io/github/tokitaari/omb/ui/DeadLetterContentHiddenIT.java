package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;

import io.github.tokitaari.omb.deadletter.DeadLetterService;
import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * With {@code omb.ui.hide-dead-letter-content=true} the dead-letter page shows failure details and
 * headers but not the message content, and downloads are refused. See docs/testing/test-catalog.md
 * (T-156, T-164).
 */
@SpringBootTest(properties = {
        "omb.ui.hide-dead-letter-content=true",
        "omb.routes[0].id=hidden-content",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.hc.in",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.hc.missing",
        "omb.routes[0].redelivery.max-redeliveries=1",
        "omb.routes[0].redelivery.initial-delay=50ms",
        "omb.routes[0].dead-letter.type=rabbitmq",
        "omb.routes[0].dead-letter.queue=omb.hc.dlq"
})
@AutoConfigureMockMvc
@org.springframework.test.annotation.DirtiesContext
class DeadLetterContentHiddenIT {

    private static BrokerClient brokers;

    @Autowired
    MockMvc mvc;

    @Autowired
    DeadLetterService deadLetters;

    @Autowired
    AuditLog auditLog;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.hc.in");
        brokers.declareRabbitQueue("omb.hc.dlq");
    }

    @AfterAll
    static void cleanUp() {
        brokers.deleteRabbitQueue("omb.hc.in");
        brokers.deleteRabbitQueue("omb.hc.dlq");
        brokers.close();
    }

    @Test
    void theContentIsNotShown() throws Exception {
        brokers.publishToRabbit("omb.hc.in", "IBAN DE89 3704 0044 0532 0130 00");
        await().atMost(Duration.ofSeconds(20)).until(() -> deadLetters.list("hidden-content", 10).size() == 1);

        String page = mvc.perform(get("/routes/hidden-content/dead-letters").with(user("olga").roles("OPERATOR")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(page).doesNotContain("IBAN", "DE89")
                .contains("Content hidden", "ombDeadLetterReason", "unroutable")
                .doesNotContain("/content\"", ">Download<");

        // T-164: the download shows the content, so the bridge refuses it and records it in the audit log.
        String id = deadLetters.list("hidden-content", 10).get(0).id();
        String body = mvc.perform(get("/routes/hidden-content/dead-letters/content?id={id}", id)
                        .with(user("olga").roles("OPERATOR")))
                .andExpect(status().isForbidden()).andReturn().getResponse().getContentAsString();
        assertThat(body).doesNotContain("IBAN");
        assertThat(auditLog.recent(5)).anySatisfy(entry -> {
            assertThat(entry.action()).isEqualTo("dead-letter.download");
            assertThat(entry.outcome()).isEqualTo("failed");
            assertThat(entry.detail()).isEqualTo("content hidden (omb.ui.hide-dead-letter-content)");
        });
    }
}
