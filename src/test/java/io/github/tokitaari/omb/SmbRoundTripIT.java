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

/**
 * Makes sure that the bridge can write a file to an SMB share and read it back with Camel {@code smb}.
 *
 * <p>Setup: Samba 4.23.10 container with share {@code Shared}. Each run uses a new directory.
 * Expected: the file content that the test reads back is equal to the written content. The bridge
 * deletes the file after the read. See docs/testing/test-catalog.md (T-03).
 */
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
