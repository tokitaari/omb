package io.github.tokitaari.omb;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.UUID;

import io.github.tokitaari.omb.support.TestInfrastructure;
import org.apache.camel.ConsumerTemplate;
import org.apache.camel.Exchange;
import org.apache.camel.ProducerTemplate;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest
class SmbRoundTripIT {

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @Autowired
    ProducerTemplate producer;

    @Autowired
    ConsumerTemplate consumer;

    @Test
    void fileWrittenToShareCanBeReadAgain() {
        String directory = "smoke-" + UUID.randomUUID();
        String payload = "hello samba " + UUID.randomUUID();

        producer.sendBodyAndHeader(TestInfrastructure.smbUri(directory), payload,
                Exchange.FILE_NAME, "message.txt");

        String received = consumer.receiveBody(TestInfrastructure.smbUri(directory) + "&delete=true",
                10_000, String.class);
        assertThat(received).isEqualTo(payload);
    }
}
