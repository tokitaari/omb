package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.BrokerClient.RawMqMessage;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * IBM MQ targets write plain {@code MQSTR} messages by default, so non-JMS applications can read
 * them; {@code message-format: jms} keeps the JMS RFH2 header. See docs/testing/test-catalog.md (T-12, T-13).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=to-mqstr",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.fmt.mqstr",
        "omb.routes[0].target.type=ibmmq",
        "omb.routes[0].target.queue=DEV.OMB.MQSTR",
        "omb.routes[1].id=to-jms",
        "omb.routes[1].source.type=rabbitmq",
        "omb.routes[1].source.queue=omb.fmt.jms",
        "omb.routes[1].target.type=ibmmq",
        "omb.routes[1].target.queue=DEV.OMB.JMS",
        "omb.routes[1].target.message-format=jms"
})
@DirtiesContext
class IbmMqMessageFormatIT {

    private static BrokerClient brokers;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.fmt.mqstr");
        brokers.declareRabbitQueue("omb.fmt.jms");
        brokers.drainMq("DEV.OMB.MQSTR");
        brokers.drainMq("DEV.OMB.JMS");
    }

    @AfterAll
    static void cleanUp() {
        brokers.deleteRabbitQueue("omb.fmt.mqstr");
        brokers.deleteRabbitQueue("omb.fmt.jms");
        brokers.close();
    }

    @Test
    void writesPlainMqstrWithoutRfh2ByDefault() {
        brokers.publishBytesToRabbit("omb.fmt.mqstr", "grüße aus rabbitmq", null);

        RawMqMessage message = brokers.receiveRawFromMq("DEV.OMB.MQSTR", 10_000);

        assertThat(message).isNotNull();
        assertThat(message.mqmdFormat()).isEqualTo("MQSTR");
        assertThat(message.body()).isEqualTo("grüße aus rabbitmq");
    }

    @Test
    void keepsJmsRfh2HeaderWhenConfigured() {
        brokers.publishBytesToRabbit("omb.fmt.jms", "jms please", null);

        RawMqMessage message = brokers.receiveRawFromMq("DEV.OMB.JMS", 10_000);

        assertThat(message).isNotNull();
        assertThat(message.mqmdFormat()).isEqualTo("MQHRF2");
    }
}
