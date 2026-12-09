package io.github.tokitaari.omb;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import io.github.tokitaari.omb.support.TestInfrastructure;
import org.apache.camel.ConsumerTemplate;
import org.apache.camel.ProducerTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
class IbmMqRoundTripIT {

    // DEV.QUEUE.1 is predefined by the IBM MQ developer image.
    private static final String ENDPOINT = "ibmmq:queue:DEV.QUEUE.1";

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @Autowired
    ProducerTemplate producer;

    @Autowired
    ConsumerTemplate consumer;

    @Test
    void messageSentToIbmMqCanBeReceivedAgain() {
        String payload = "hello ibm mq " + UUID.randomUUID();

        producer.sendBody(ENDPOINT, payload);

        assertThat(consumer.receiveBody(ENDPOINT, 10_000, String.class)).isEqualTo(payload);
    }
}
