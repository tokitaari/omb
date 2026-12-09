package io.github.tokitaari.omb.configstore;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import io.github.tokitaari.omb.config.ConfigCodec;
import io.github.tokitaari.omb.config.ConfigFormat;
import io.github.tokitaari.omb.config.OmbProperties;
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
 * The connection test of the configuration editor finds queues, exchanges and SMB shares that do
 * not exist before a configuration is applied. See docs/testing/test-catalog.md (T-64).
 */
@SpringBootTest
@DirtiesContext
class ConnectionTesterIT {

    private static BrokerClient brokers;

    @Autowired
    ConnectionTester tester;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.ct.in");
    }

    @AfterAll
    static void cleanUp() {
        brokers.deleteRabbitQueue("omb.ct.in");
        brokers.close();
    }

    @Test
    void reportsEachEndpointOfEachRoute() {
        String yaml = """
                omb:
                  smb:
                    good: {host: %1$s, port: %2$d, share: Shared, username: omb, password: omb-secret}
                    bad: {host: %1$s, port: %2$d, share: Shared, username: omb, password: wrong}
                  routes:
                    - id: rabbit
                      source: {type: rabbitmq, queue: omb.ct.in}
                      target: {type: rabbitmq, queue: omb.ct.missing}
                      redelivery: {max-redeliveries: 1}
                      dead-letter: {type: rabbitmq, exchange: amq.direct, routing-key: x}
                    - id: mq
                      source: {type: ibmmq, queue: DEV.OMB.IN}
                      target: {type: ibmmq, queue: DEV.OMB.NOT.THERE}
                    - id: files
                      source: {type: rabbitmq, queue: omb.ct.in}
                      target: {type: smb, connection: good, directory: ct-not-yet}
                    - id: denied
                      source: {type: smb, connection: bad, directory: in}
                      target: {type: rabbitmq, exchange: omb.ct.no.exchange, routing-key: x}
                """.formatted(TestInfrastructure.SAMBA.getHost(), TestInfrastructure.SAMBA.getMappedPort(445));
        OmbProperties config = new ConfigCodec().read(yaml, ConfigFormat.YAML).config();

        List<ConnectionTester.Check> checks = tester.test(config);

        assertThat(checks).extracting(c -> c.route() + " " + c.role() + " " + c.ok()).containsExactly(
                "rabbit source true", "rabbit target false", "rabbit dead-letter true",
                "mq source true", "mq target false",
                "files source true", "files target true",
                "denied source false", "denied target false");
        assertThat(checks.get(1).detail()).contains("omb.ct.missing");
        assertThat(checks.get(4).detail()).contains("2085");
        assertThat(checks.get(6).detail()).contains("created");
        assertThat(checks.get(8).detail()).contains("omb.ct.no.exchange");
    }
}
