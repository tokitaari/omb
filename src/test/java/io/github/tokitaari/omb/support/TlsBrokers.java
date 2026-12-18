package io.github.tokitaari.omb.support;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * RabbitMQ brokers and an IBM MQ queue manager ({@code QM3}) that accept only TLS. Their
 * certificates come from a test CA that the start generates ({@link TestCertificates}). The images
 * are the same as in {@link TestInfrastructure}. They start one time for each JVM, at the first use.
 *
 * <ul>
 * <li>{@link #RABBITMQ_TLS}: AMQPS, a client certificate is optional.</li>
 * <li>{@link #RABBITMQ_MTLS}: AMQPS, a client certificate signed by the test CA is required.</li>
 * <li>{@link #IBM_MQ_TLS}: channel {@code DEV.APP.SVRCONN} with TLS (client certificate optional)
 * and channel {@code OMB.MTLS.SVRCONN} that requires a client certificate.</li>
 * </ul>
 *
 * The server certificates name only the host {@code localhost}. Thus a connection through
 * {@code 127.0.0.1} fails host name verification.
 */
public final class TlsBrokers {

    public static final String MTLS_CHANNEL = "OMB.MTLS.SVRCONN";

    /** Label of a second queue manager certificate that names the host {@code mq.example} instead of {@code localhost}. */
    public static final String OTHER_NAME_LABEL = "othername";

    /** Test certificates: {@code ca.crt}, {@code server/}, {@code client/} (PEM), {@code truststore.p12}, {@code client.p12}. */
    public static final Path CERTIFICATES;
    public static final String STORE_PASSWORD = "store-secret";

    public static final TestCertificates.Authority CA;

    public static final RabbitMQContainer RABBITMQ_TLS;
    public static final RabbitMQContainer RABBITMQ_MTLS;
    public static final GenericContainer<?> IBM_MQ_TLS;

    /** IBM MQ queues on QM3 used by the TLS tests. */
    public static final List<String> QM3_QUEUES = List.of("DEV.OMB.TLS.IN", "DEV.OMB.TLS.OUT");

    static {
        try {
            CERTIFICATES = Files.createTempDirectory("omb-tls-");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        CA = TestCertificates.authority("OMB Test CA", Duration.ofDays(365));
        CA.writeCa(CERTIFICATES.resolve("ca.crt"));
        CA.writeTruststore(CERTIFICATES.resolve("truststore.p12"), STORE_PASSWORD);
        CA.server("localhost", List.of("localhost"), Duration.ofDays(90)).writePem(CERTIFICATES.resolve("server"));
        CA.server("mq.example", List.of("mq.example"), Duration.ofDays(90)).writePem(CERTIFICATES.resolve("othername"));
        TestCertificates.Issued client = CA.client("omb-bridge", Duration.ofDays(30));
        client.writePem(CERTIFICATES.resolve("client"));
        client.writeKeystore(CERTIFICATES.resolve("client.p12"), STORE_PASSWORD);
        TestCertificates.makeReadable(CERTIFICATES);

        RABBITMQ_TLS = rabbit(false);
        RABBITMQ_MTLS = rabbit(true);
        IBM_MQ_TLS = ibmMq();
        RABBITMQ_TLS.start();
        RABBITMQ_MTLS.start();
        IBM_MQ_TLS.start();
        configureIbmMq();
    }

    private TlsBrokers() {
    }

    @SuppressWarnings("resource")
    private static RabbitMQContainer rabbit(boolean requireClientCertificate) {
        Path config = CERTIFICATES.resolve("rabbitmq-" + requireClientCertificate + ".conf");
        try {
            Files.writeString(config, """
                    loopback_users = none
                    listeners.tcp = none
                    listeners.ssl.default = 5671
                    ssl_options.cacertfile = /etc/omb-tls/ca.crt
                    ssl_options.certfile = /etc/omb-tls/tls.crt
                    ssl_options.keyfile = /etc/omb-tls/tls.key
                    ssl_options.verify = verify_peer
                    ssl_options.fail_if_no_peer_cert = %s
                    """.formatted(requireClientCertificate));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        Path server = CERTIFICATES.resolve("server");
        return new RabbitMQContainer(DockerImageName.parse("rabbitmq:4.4.1-management"))
                .withRabbitMQConfigSysctl(MountableFile.forHostPath(config, 0644))
                .withCopyFileToContainer(MountableFile.forHostPath(server.resolve("ca.crt"), 0644), "/etc/omb-tls/ca.crt")
                .withCopyFileToContainer(MountableFile.forHostPath(server.resolve("tls.crt"), 0644), "/etc/omb-tls/tls.crt")
                .withCopyFileToContainer(MountableFile.forHostPath(server.resolve("tls.key"), 0644), "/etc/omb-tls/tls.key")
                .waitingFor(Wait.forLogMessage(".*Server startup complete.*", 1).withStartupTimeout(Duration.ofMinutes(2)));
    }

    @SuppressWarnings("resource")
    private static GenericContainer<?> ibmMq() {
        Path server = CERTIFICATES.resolve("server");
        // The developer image creates a key repository from /etc/mqm/pki/keys/<label> and trusts /etc/mqm/pki/trust/<n>.
        return new GenericContainer<>(DockerImageName.parse("icr.io/ibm-messaging/mq:10.0.1.0-r2"))
                .withEnv("LICENSE", "accept")
                .withEnv("MQ_QMGR_NAME", "QM3")
                .withEnv("MQ_APP_USER", "app")
                .withEnv("MQ_APP_PASSWORD", TestInfrastructure.MQ_APP_PASSWORD)
                .withEnv("MQ_ADMIN_PASSWORD", "omb-admin")
                .withCopyFileToContainer(MountableFile.forHostPath(server.resolve("tls.key"), 0644), "/etc/mqm/pki/keys/default/tls.key")
                .withCopyFileToContainer(MountableFile.forHostPath(server.resolve("tls.crt"), 0644), "/etc/mqm/pki/keys/default/tls.crt")
                .withCopyFileToContainer(MountableFile.forHostPath(server.resolve("ca.crt"), 0644), "/etc/mqm/pki/keys/default/ca.crt")
                .withCopyFileToContainer(MountableFile.forHostPath(server.resolve("ca.crt"), 0644), "/etc/mqm/pki/trust/0/ca.crt")
                .withCopyFileToContainer(MountableFile.forHostPath(CERTIFICATES.resolve("othername/tls.key"), 0644), "/etc/mqm/pki/keys/othername/tls.key")
                .withCopyFileToContainer(MountableFile.forHostPath(CERTIFICATES.resolve("othername/tls.crt"), 0644), "/etc/mqm/pki/keys/othername/tls.crt")
                .withCopyFileToContainer(MountableFile.forHostPath(CERTIFICATES.resolve("othername/ca.crt"), 0644), "/etc/mqm/pki/keys/othername/ca.crt")
                .withExposedPorts(1414)
                .waitingFor(Wait.forLogMessage(".*Started web server.*", 1).withStartupTimeout(Duration.ofMinutes(3)));
    }

    private static void configureIbmMq() {
        TestInfrastructure.defineMqQueues(IBM_MQ_TLS, "QM3", QM3_QUEUES);
        String mqsc = String.join("\\n",
                "DEFINE CHANNEL(" + MTLS_CHANNEL + ") CHLTYPE(SVRCONN) TRPTYPE(TCP) SSLCIPH(ANY_TLS12_OR_HIGHER) SSLCAUTH(REQUIRED) REPLACE",
                "SET CHLAUTH('" + MTLS_CHANNEL + "') TYPE(ADDRESSMAP) ADDRESS('*') USERSRC(CHANNEL) CHCKCLNT(REQUIRED) ACTION(REPLACE)",
                "DISPLAY CHANNEL(DEV.APP.SVRCONN) SSLCIPH SSLCAUTH");
        try {
            var result = IBM_MQ_TLS.execInContainer("bash", "-c", "printf '" + mqsc + "\\n' | runmqsc QM3");
            if (result.getExitCode() != 0 || !result.getStdout().contains("SSLCIPH(ANY_TLS12_OR_HIGHER)")) {
                throw new IllegalStateException("runmqsc failed: " + result.getStdout() + result.getStderr());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /**
     * Switches the certificate QM3 presents: {@link #OTHER_NAME_LABEL} or {@code default}. The
     * developer image imports every key under /etc/mqm/pki/keys with its directory name as label.
     */
    public static void useIbmMqCertificate(String label) {
        try {
            var result = IBM_MQ_TLS.execInContainer("bash", "-c",
                    "printf \"ALTER QMGR CERTLABL('" + label + "')\\nREFRESH SECURITY TYPE(SSL)\\n\" | runmqsc QM3");
            if (result.getExitCode() != 0) {
                throw new IllegalStateException("runmqsc failed: " + result.getStdout() + result.getStderr());
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Connection name of QM3 in MQ syntax, through the given host. */
    public static String qm3ConnName(String host) {
        return host + "(" + IBM_MQ_TLS.getMappedPort(1414) + ")";
    }

    public static Path file(String name) {
        return CERTIFICATES.resolve(name);
    }
}
