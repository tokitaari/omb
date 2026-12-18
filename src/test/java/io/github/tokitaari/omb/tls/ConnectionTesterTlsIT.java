package io.github.tokitaari.omb.tls;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import io.github.tokitaari.omb.bridge.MessagingConnections;
import io.github.tokitaari.omb.config.ConfigCodec;
import io.github.tokitaari.omb.config.ConfigFormat;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.config.RabbitMqConnection;
import io.github.tokitaari.omb.config.TlsSettings;
import io.github.tokitaari.omb.configstore.ConnectionTester;
import io.github.tokitaari.omb.support.TestCertificates;
import io.github.tokitaari.omb.support.TestInfrastructure;
import io.github.tokitaari.omb.support.TlsBrokers;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;

/**
 * The connection test of the configuration editor explains TLS failures of RabbitMQ and IBM MQ
 * connections in plain words ({@link TlsErrors}). The brokers accept only TLS ({@link TlsBrokers}).
 * The failures: untrusted server, missing client certificate, host name not in the certificate, a
 * port without TLS, and IBM MQ reason codes. See docs/testing/test-catalog.md (T-96).
 */
class ConnectionTesterTlsIT {

    private static final String QUEUE = "omb.ct.tls";
    private static final String CIPHER = "TLS_AES_256_GCM_SHA384";

    @TempDir
    static Path dir;

    private static Path otherCa;

    /** Connections run without the bridge: named connections get their own factories in the test. */
    private final ConnectionTester tester = new ConnectionTester(null);

    @BeforeAll
    static void prepare() {
        otherCa = TestCertificates.authority("Other CA", Duration.ofDays(30)).writeCa(dir.resolve("other-ca.crt"));
        TlsSettings trust = new TlsSettings(null, TlsBrokers.file("ca.crt").toString(), null, null, null, null, null,
                null, null, null, null, null);
        CachingConnectionFactory factory = MessagingConnections.newRabbitFactory("ct-tls", new RabbitMqConnection(
                "localhost", TlsBrokers.RABBITMQ_TLS.getMappedPort(5671), null, TlsBrokers.RABBITMQ_TLS.getAdminUsername(),
                TlsBrokers.RABBITMQ_TLS.getAdminPassword(), trust));
        try {
            new RabbitAdmin(factory).declareQueue(new Queue(QUEUE));
        } finally {
            factory.destroy();
        }
    }

    /** The detail of the source check of a route with one RabbitMQ connection. */
    private String rabbit(String host, int port, String user, String password, String tls) {
        return detail("""
                omb:
                  rabbitmq:
                    connections:
                      c: {host: %s, port: %d, username: %s, password: %s, tls: %s}
                  routes:
                    - id: r
                      source: {type: rabbitmq, connection: c, queue: %s}
                      target: {type: rabbitmq, connection: c, queue: %s}
                """.formatted(host, port, user, password, tls, QUEUE, QUEUE));
    }

    private String ibmMq(String channel, String tls) {
        return detail("""
                omb:
                  ibmmq:
                    connections:
                      c: {queue-manager: QM3, channel: %s, conn-name: "%s", user: app, password: %s, tls: %s}
                  routes:
                    - id: r
                      source: {type: ibmmq, connection: c, queue: DEV.OMB.TLS.IN}
                      target: {type: ibmmq, connection: c, queue: DEV.OMB.TLS.OUT}
                """.formatted(channel, TlsBrokers.qm3ConnName("localhost"), TestInfrastructure.MQ_APP_PASSWORD, tls));
    }

    private String detail(String yaml) {
        ConfigCodec.Result read = new ConfigCodec().read(yaml, ConfigFormat.YAML);
        assertThat(read.errors()).isEmpty();
        OmbProperties config = read.config();
        List<ConnectionTester.Check> checks = tester.test(config);
        return checks.get(0).detail();
    }

    private static String ca() {
        return "{ca: " + TlsBrokers.file("ca.crt") + "}";
    }

    private String tlsRabbit(String host, String tls) {
        return rabbit(host, TlsBrokers.RABBITMQ_TLS.getMappedPort(5671), TlsBrokers.RABBITMQ_TLS.getAdminUsername(),
                TlsBrokers.RABBITMQ_TLS.getAdminPassword(), tls);
    }

    @Test
    void rabbitMqOverTlsPasses() {
        assertThat(tlsRabbit("localhost", ca())).startsWith("queue " + QUEUE + " exists");
    }

    @Test
    void rabbitMqServerNotTrusted() {
        assertThat(tlsRabbit("localhost", "{ca: " + otherCa + "}")).isEqualTo("TLS: the server certificate is not"
                + " trusted. It is not signed by the certificate authority in ca or truststore.");
    }

    @Test
    void rabbitMqHostNameNotInTheCertificate() {
        assertThat(tlsRabbit("127.0.0.1", ca())).isEqualTo("TLS: the host name 127.0.0.1 is not named in the server"
                + " certificate. Connect with a name the certificate lists, or set verify-hostname: false.");
    }

    @Test
    void rabbitMqRequiresAClientCertificate() {
        assertThat(rabbit("localhost", TlsBrokers.RABBITMQ_MTLS.getMappedPort(5671),
                TlsBrokers.RABBITMQ_MTLS.getAdminUsername(), TlsBrokers.RABBITMQ_MTLS.getAdminPassword(), ca()))
                .isEqualTo("TLS: the server requires a client certificate it trusts. Set certificate and private-key,"
                        + " or keystore, with a certificate its certificate authority signed.");
    }

    @Test
    void rabbitMqPortWithoutTls() {
        assertThat(rabbit("localhost", TestInfrastructure.RABBITMQ.getMappedPort(5672),
                TestInfrastructure.RABBITMQ.getAdminUsername(), TestInfrastructure.RABBITMQ.getAdminPassword(), ca()))
                .isEqualTo("TLS: the server does not answer with TLS on this port. Check the port (RabbitMQ uses 5671"
                        + " for TLS) or switch tls off.");
    }

    @Test
    void rabbitMqMissingCaFile() {
        Path missing = dir.resolve("missing.crt");
        assertThat(tlsRabbit("localhost", "{ca: " + missing + "}"))
                .isEqualTo("tls.ca: cannot read " + missing + " (file not found)");
    }

    @Test
    void ibmMqOverTlsPasses() {
        assertThat(ibmMq("DEV.APP.SVRCONN", "{ca: " + TlsBrokers.file("ca.crt") + ", cipher-suite: " + CIPHER + "}"))
                .isEqualTo("queue DEV.OMB.TLS.IN can be read");
    }

    @Test
    void ibmMqServerNotTrusted() {
        assertThat(ibmMq("DEV.APP.SVRCONN", "{ca: " + otherCa + ", cipher-suite: " + CIPHER + "}"))
                .isEqualTo("TLS: the server certificate is not trusted. It is not signed by the certificate authority"
                        + " in ca or truststore.");
    }

    @Test
    void ibmMqPeerNameMismatch() {
        assertThat(ibmMq("DEV.APP.SVRCONN", "{ca: " + TlsBrokers.file("ca.crt") + ", cipher-suite: " + CIPHER
                + ", peer-name: \"CN=qm.example\"}"))
                .isEqualTo("IBM MQ (reason 2398): the queue manager's certificate does not match peer-name.");
    }

    @Test
    void ibmMqChannelRequiresAClientCertificate() {
        assertThat(ibmMq(TlsBrokers.MTLS_CHANNEL, "{ca: " + TlsBrokers.file("ca.crt") + ", cipher-suite: " + CIPHER + "}"))
                .isEqualTo("IBM MQ (AMQ9503): the queue manager ended the channel negotiation. A TLS channel that"
                        + " requires a client certificate (SSLCAUTH(REQUIRED)) refuses connections without a trusted one."
                        + " The queue manager's error log names the cause.");
    }
}
