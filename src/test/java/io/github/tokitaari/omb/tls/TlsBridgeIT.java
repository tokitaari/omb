package io.github.tokitaari.omb.tls;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import io.github.tokitaari.omb.bridge.MessagingConnections;
import io.github.tokitaari.omb.config.ActiveConfiguration;
import io.github.tokitaari.omb.config.IbmMqConnection;
import io.github.tokitaari.omb.config.RabbitMqConnection;
import io.github.tokitaari.omb.config.TlsSettings;
import io.github.tokitaari.omb.configstore.ConnectionTester;
import io.github.tokitaari.omb.support.TestInfrastructure;
import io.github.tokitaari.omb.support.TlsBrokers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.jms.core.JmsTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

/**
 * The bridge with TLS on all connections:
 * <ul>
 *   <li>The default RabbitMQ connection ({@code omb.rabbitmq.tls}) and the default IBM MQ connection
 *       ({@code omb.ibmmq.tls}, queue manager QM3) use TLS with the CA from a PEM file.</li>
 *   <li>The named RabbitMQ connection {@code partner} uses mutual TLS with a client certificate
 *       from PEM files.</li>
 * </ul>
 * Messages go in the two directions. Readiness and the connection test pass. The certificate expiry
 * metric shows each TLS connection. See docs/testing/test-catalog.md (T-91).
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        // This test reads the health components; by default only admins see them (T-149).
        "management.endpoint.health.show-details=always",
        // Default IBM MQ (QM3, TLS) -> named RabbitMQ broker 'partner' (mutual TLS).
        "omb.routes[0].id=qm3-to-partner",
        "omb.routes[0].source.type=ibmmq",
        "omb.routes[0].source.queue=DEV.OMB.TLS.IN",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.connection=partner",
        "omb.routes[0].target.queue=tls.out",
        // Default RabbitMQ (TLS) -> default IBM MQ (QM3, TLS).
        "omb.routes[1].id=rabbit-to-qm3",
        "omb.routes[1].source.type=rabbitmq",
        "omb.routes[1].source.queue=tls.in",
        "omb.routes[1].target.type=ibmmq",
        "omb.routes[1].target.queue=DEV.OMB.TLS.OUT",
        "omb.ibmmq.tls.cipher-suite=TLS_AES_256_GCM_SHA384",
        "omb.rabbitmq.connections.partner.host=localhost",
        "omb.rabbitmq.connections.partner.password=${OMB_RABBITMQ_PARTNER_PASSWORD}"
})
@DirtiesContext
class TlsBridgeIT {

    private static CachingConnectionFactory rabbitTls;
    private static CachingConnectionFactory rabbitMtls;
    private static JmsTemplate qm3;

    @Autowired
    ConnectionTester tester;

    @Autowired
    ActiveConfiguration active;

    @LocalManagementPort
    int managementPort;

    private static TlsSettings caOnly() {
        return new TlsSettings(null, TlsBrokers.file("ca.crt").toString(), null, null, null, null, null, null, null,
                null, null, null);
    }

    private static TlsSettings mutual() {
        return new TlsSettings(null, TlsBrokers.file("ca.crt").toString(), null, null,
                TlsBrokers.file("client/tls.crt").toString(), TlsBrokers.file("client/tls.key").toString(), null, null,
                null, null, null, null);
    }

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
        registry.add("spring.rabbitmq.host", () -> "localhost");
        registry.add("spring.rabbitmq.port", () -> TlsBrokers.RABBITMQ_TLS.getMappedPort(5671));
        registry.add("spring.rabbitmq.username", TlsBrokers.RABBITMQ_TLS::getAdminUsername);
        registry.add("spring.rabbitmq.password", TlsBrokers.RABBITMQ_TLS::getAdminPassword);
        registry.add("omb.rabbitmq.tls.ca", () -> TlsBrokers.file("ca.crt").toString());
        registry.add("omb.ibmmq.queue-manager", () -> "QM3");
        registry.add("omb.ibmmq.conn-name", () -> TlsBrokers.qm3ConnName("localhost"));
        registry.add("omb.ibmmq.tls.ca", () -> TlsBrokers.file("ca.crt").toString());
        registry.add("omb.rabbitmq.connections.partner.port", () -> TlsBrokers.RABBITMQ_MTLS.getMappedPort(5671));
        registry.add("omb.rabbitmq.connections.partner.username", TlsBrokers.RABBITMQ_MTLS::getAdminUsername);
        registry.add("OMB_RABBITMQ_PARTNER_PASSWORD", TlsBrokers.RABBITMQ_MTLS::getAdminPassword);
        registry.add("omb.rabbitmq.connections.partner.tls.ca", () -> TlsBrokers.file("ca.crt").toString());
        registry.add("omb.rabbitmq.connections.partner.tls.certificate", () -> TlsBrokers.file("client/tls.crt").toString());
        registry.add("omb.rabbitmq.connections.partner.tls.private-key", () -> TlsBrokers.file("client/tls.key").toString());
    }

    @BeforeAll
    static void prepare() {
        rabbitTls = MessagingConnections.newRabbitFactory("test-tls", new RabbitMqConnection("localhost",
                TlsBrokers.RABBITMQ_TLS.getMappedPort(5671), null, TlsBrokers.RABBITMQ_TLS.getAdminUsername(),
                TlsBrokers.RABBITMQ_TLS.getAdminPassword(), caOnly()));
        rabbitMtls = MessagingConnections.newRabbitFactory("test-mtls", new RabbitMqConnection("localhost",
                TlsBrokers.RABBITMQ_MTLS.getMappedPort(5671), null, TlsBrokers.RABBITMQ_MTLS.getAdminUsername(),
                TlsBrokers.RABBITMQ_MTLS.getAdminPassword(), mutual()));
        new RabbitAdmin(rabbitTls).declareQueue(new Queue("tls.in"));
        new RabbitAdmin(rabbitMtls).declareQueue(new Queue("tls.out"));
        TlsSettings mq = new TlsSettings(null, TlsBrokers.file("ca.crt").toString(), null, null, null, null, null, null,
                null, null, "TLS_AES_256_GCM_SHA384", null);
        qm3 = new JmsTemplate(MessagingConnections.newIbmMqFactory(new IbmMqConnection("QM3", "DEV.APP.SVRCONN",
                TlsBrokers.qm3ConnName("localhost"), "app", TestInfrastructure.MQ_APP_PASSWORD, mq)));
        qm3.setReceiveTimeout(15_000);
    }

    @AfterAll
    static void cleanUp() {
        rabbitTls.destroy();
        rabbitMtls.destroy();
    }

    @Test
    void messagesFlowOverTlsInBothDirections() {
        qm3.convertAndSend("DEV.OMB.TLS.IN", "from QM3 over TLS");
        assertThat(new RabbitTemplate(rabbitMtls).receiveAndConvert("tls.out", 15_000)).isEqualTo("from QM3 over TLS");

        new RabbitTemplate(rabbitTls).convertAndSend("tls.in", "from RabbitMQ over TLS");
        assertThat(qm3.receiveAndConvert("DEV.OMB.TLS.OUT")).isEqualTo("from RabbitMQ over TLS");
    }

    @Test
    void readinessAndConnectionTestPassOverTls() {
        String body = RestClient.create("http://localhost:" + managementPort)
                .get().uri("/actuator/health/readiness").retrieve().body(String.class);
        DocumentContext health = JsonPath.parse(body);
        assertThat(health.read("$.status", String.class)).isEqualTo("UP");
        assertThat(health.read("$.components.rabbit.status", String.class)).isEqualTo("UP");
        assertThat(health.read("$.components.jms.status", String.class)).isEqualTo("UP");
        assertThat(health.read("$.components.rabbitConnections.details.partner", String.class)).isEqualTo("UP");

        List<ConnectionTester.Check> checks = tester.test(active.get());
        assertThat(checks).hasSize(4).allSatisfy(check -> assertThat(check.ok()).as(check.toString()).isTrue());
    }

    @Test
    void certificateExpiryIsExportedForEveryTlsConnection() {
        String metrics = RestClient.create("http://localhost:" + managementPort)
                .get().uri("/actuator/prometheus").retrieve().body(String.class);
        assertThat(metrics.lines().filter(l -> l.startsWith("omb_tls_certificate_expiry_seconds{")))
                .anySatisfy(l -> assertThat(l).contains("certificate=\"ca\"", "connection=\"default\"", "system=\"rabbitmq\""))
                .anySatisfy(l -> assertThat(l).contains("certificate=\"ca\"", "connection=\"default\"", "system=\"ibmmq\""))
                .anySatisfy(l -> assertThat(l).contains("certificate=\"ca\"", "connection=\"partner\"", "system=\"rabbitmq\""))
                .anySatisfy(l -> assertThat(l).contains("certificate=\"client\"", "connection=\"partner\"", "system=\"rabbitmq\""))
                .hasSize(4);
    }
}
