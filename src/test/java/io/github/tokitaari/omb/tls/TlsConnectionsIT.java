package io.github.tokitaari.omb.tls;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.tokitaari.omb.bridge.MessagingConnections;
import io.github.tokitaari.omb.config.IbmMqConnection;
import io.github.tokitaari.omb.config.RabbitMqConnection;
import io.github.tokitaari.omb.config.TlsSettings;
import io.github.tokitaari.omb.support.TestCertificates;
import io.github.tokitaari.omb.support.TestInfrastructure;
import io.github.tokitaari.omb.support.TlsBrokers;
import jakarta.jms.ConnectionFactory;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.amqp.core.Queue;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jms.core.JmsTemplate;

/**
 * Named RabbitMQ and IBM MQ connections over TLS against brokers that accept only TLS
 * ({@link TlsBrokers}). The tests cover PEM and PKCS12, mutual TLS, host name verification, the
 * peer name of the queue manager, and the refusal of untrusted servers. They use the connection
 * factories of the bridge ({@link MessagingConnections#newRabbitFactory},
 * {@link MessagingConnections#newIbmMqFactory}). See docs/testing/test-catalog.md (T-90).
 */
class TlsConnectionsIT {

    private static final String QUEUE = "tls.check";

    @TempDir
    Path dir;

    private static TlsSettings pemTrust() {
        return new TlsSettings(null, TlsBrokers.file("ca.crt").toString(), null, null, null, null, null, null, null,
                null, null, null);
    }

    private static TlsSettings pemMutual() {
        Path client = TlsBrokers.file("client");
        return new TlsSettings(null, TlsBrokers.file("ca.crt").toString(), null, null, client.resolve("tls.crt").toString(),
                client.resolve("tls.key").toString(), null, null, null, null, null, null);
    }

    private static TlsSettings pkcs12Mutual(String cipherSuite, String peerName, Boolean verifyHostname) {
        return new TlsSettings(null, null, TlsBrokers.file("truststore.p12").toString(), TlsBrokers.STORE_PASSWORD, null,
                null, null, TlsBrokers.file("client.p12").toString(), TlsBrokers.STORE_PASSWORD, verifyHostname,
                cipherSuite, peerName);
    }

    // ---- RabbitMQ ---------------------------------------------------------------------------

    private static RabbitMqConnection rabbit(org.testcontainers.rabbitmq.RabbitMQContainer broker, String host,
            TlsSettings tls) {
        return new RabbitMqConnection(host, broker.getMappedPort(5671), null, broker.getAdminUsername(),
                broker.getAdminPassword(), tls);
    }

    /** Declares a queue, sends a message through the bridge's factory and reads it back. */
    private static String roundTrip(RabbitMqConnection settings) {
        CachingConnectionFactory factory = MessagingConnections.newRabbitFactory("tls-test", settings);
        try {
            new RabbitAdmin(factory).declareQueue(new Queue(QUEUE));
            RabbitTemplate template = new RabbitTemplate(factory);
            template.convertAndSend(QUEUE, "over tls");
            Object received = template.receiveAndConvert(QUEUE, 5_000);
            return (String) received;
        } finally {
            factory.destroy();
        }
    }

    @Test
    void rabbitMqWithCaFromPem() {
        assertThat(roundTrip(rabbit(TlsBrokers.RABBITMQ_TLS, "localhost", pemTrust()))).isEqualTo("over tls");
    }

    @Test
    void rabbitMqWithoutTlsCannotConnectToATlsOnlyBroker() {
        assertThatThrownBy(() -> roundTrip(rabbit(TlsBrokers.RABBITMQ_TLS, "localhost", null)))
                .isInstanceOf(org.springframework.amqp.AmqpException.class);
    }

    @Test
    void rabbitMqMutualTlsNeedsTheClientCertificate() {
        assertThatThrownBy(() -> roundTrip(rabbit(TlsBrokers.RABBITMQ_MTLS, "localhost", pemTrust())))
                .isInstanceOf(org.springframework.amqp.AmqpException.class);
        assertThat(roundTrip(rabbit(TlsBrokers.RABBITMQ_MTLS, "localhost", pemMutual()))).isEqualTo("over tls");
        assertThat(roundTrip(rabbit(TlsBrokers.RABBITMQ_MTLS, "localhost", pkcs12Mutual(null, null, null))))
                .isEqualTo("over tls");
    }

    @Test
    void rabbitMqVerifiesTheHostNameUnlessSwitchedOff() {
        // The server certificate names only localhost.
        assertThatThrownBy(() -> roundTrip(rabbit(TlsBrokers.RABBITMQ_TLS, "127.0.0.1", pemTrust())))
                .isInstanceOf(org.springframework.amqp.AmqpException.class)
                .rootCause().hasMessageContaining("127.0.0.1");
        TlsSettings noVerification = new TlsSettings(null, TlsBrokers.file("ca.crt").toString(), null, null, null, null,
                null, null, null, false, null, null);
        assertThat(roundTrip(rabbit(TlsBrokers.RABBITMQ_TLS, "127.0.0.1", noVerification))).isEqualTo("over tls");
    }

    @Test
    void rabbitMqRefusesAServerOfAnotherCa() {
        Path otherCa = TestCertificates.authority("Other CA", Duration.ofDays(30)).writeCa(dir.resolve("other.crt"));
        TlsSettings other = new TlsSettings(null, otherCa.toString(), null, null, null, null, null, null, null, null,
                null, null);
        assertThatThrownBy(() -> roundTrip(rabbit(TlsBrokers.RABBITMQ_TLS, "localhost", other)))
                .isInstanceOf(org.springframework.amqp.AmqpException.class)
                .rootCause().hasMessageContaining("unable to find valid certification path");
    }

    // ---- IBM MQ -----------------------------------------------------------------------------

    private static final String CIPHER = "TLS_AES_256_GCM_SHA384";

    private static IbmMqConnection mq(String host, String channel, TlsSettings tls) {
        return new IbmMqConnection("QM3", channel, TlsBrokers.qm3ConnName(host), "app", TestInfrastructure.MQ_APP_PASSWORD,
                tls);
    }

    private static TlsSettings mqPem(String peerName, Boolean verifyHostname) {
        return new TlsSettings(null, TlsBrokers.file("ca.crt").toString(), null, null, null, null, null, null, null,
                verifyHostname, CIPHER, peerName);
    }

    private static String mqRoundTrip(IbmMqConnection settings) {
        ConnectionFactory factory = MessagingConnections.newIbmMqFactory(settings);
        JmsTemplate template = new JmsTemplate(factory);
        template.setReceiveTimeout(5_000);
        template.convertAndSend("DEV.OMB.TLS.IN", "over tls");
        return (String) template.receiveAndConvert("DEV.OMB.TLS.IN");
    }

    @Test
    void ibmMqWithCaFromPem() {
        assertThat(mqRoundTrip(mq("localhost", "DEV.APP.SVRCONN", mqPem(null, null)))).isEqualTo("over tls");
    }

    @Test
    void ibmMqWithoutTlsCannotUseATlsChannel() {
        assertThatThrownBy(() -> mqRoundTrip(mq("localhost", "DEV.APP.SVRCONN", null)))
                .hasMessageContaining("2397");
    }

    @Test
    void ibmMqMutualTlsNeedsTheClientCertificate() {
        assertThatThrownBy(() -> mqRoundTrip(mq("localhost", TlsBrokers.MTLS_CHANNEL, mqPem(null, null))))
                .isInstanceOf(org.springframework.jms.JmsException.class);
        assertThat(mqRoundTrip(mq("localhost", TlsBrokers.MTLS_CHANNEL, pkcs12Mutual(CIPHER, null, null))))
                .isEqualTo("over tls");
    }

    @Test
    void ibmMqVerifiesHostNameAndPeerName() {
        // A queue manager certificate that names mq.example, not localhost.
        TlsBrokers.useIbmMqCertificate(TlsBrokers.OTHER_NAME_LABEL);
        try {
            assertThatThrownBy(() -> mqRoundTrip(mq("localhost", "DEV.APP.SVRCONN", mqPem(null, null))))
                    .isInstanceOf(org.springframework.jms.JmsException.class)
                    .rootCause().hasMessageContaining("localhost");
            assertThat(mqRoundTrip(mq("localhost", "DEV.APP.SVRCONN", mqPem(null, false)))).isEqualTo("over tls");
        } finally {
            TlsBrokers.useIbmMqCertificate("default");
        }
        // SSLPEERNAME: the distinguished name of the queue manager's certificate must match.
        assertThat(mqRoundTrip(mq("localhost", "DEV.APP.SVRCONN", mqPem("CN=localhost", null)))).isEqualTo("over tls");
        assertThatThrownBy(() -> mqRoundTrip(mq("localhost", "DEV.APP.SVRCONN", mqPem("CN=qm.example", null))))
                .hasMessageContaining("2398");
    }

    @Test
    void ibmMqRefusesAServerOfAnotherCa() {
        Path otherCa = TestCertificates.authority("Other CA", Duration.ofDays(30)).writeCa(dir.resolve("other.crt"));
        TlsSettings other = new TlsSettings(null, otherCa.toString(), null, null, null, null, null, null, null, null,
                CIPHER, null);
        assertThatThrownBy(() -> mqRoundTrip(mq("localhost", "DEV.APP.SVRCONN", other)))
                .isInstanceOf(org.springframework.jms.JmsException.class);
    }
}
