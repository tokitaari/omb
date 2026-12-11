package io.github.tokitaari.omb.tls;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLHandshakeException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import io.github.tokitaari.omb.config.TlsSettings;
import io.github.tokitaari.omb.support.TestCertificates;
import io.github.tokitaari.omb.support.TestCertificates.Authority;
import io.github.tokitaari.omb.support.TestCertificates.Issued;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Building SSL contexts from PEM files and PKCS12 stores, with TLS handshakes against a local TLS
 * server: trust, mutual TLS, hostname verification and readable errors. See
 * docs/testing/test-catalog.md (T-88).
 */
class TlsContextsTest {

    @TempDir
    static Path dir;

    static Authority ca;
    static Authority otherCa;
    static Path server;
    static Path client;

    @BeforeAll
    static void certificates() {
        ca = TestCertificates.authority("OMB Test CA", Duration.ofDays(365));
        otherCa = TestCertificates.authority("Other CA", Duration.ofDays(365));
        server = ca.server("localhost", List.of("localhost", "127.0.0.1"), Duration.ofDays(30)).writePem(dir.resolve("server"));
        client = ca.client("omb", Duration.ofDays(60)).writePem(dir.resolve("client"));
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    @AfterEach
    void stop() {
        executor.shutdownNow();
    }

    private static TlsSettings trust(Path caFile) {
        return new TlsSettings(null, caFile.toString(), null, null, null, null, null, null, null, null, null, null);
    }

    private static TlsSettings mutual(Path caFile, Path certificate, Path key, String keyPassword) {
        return new TlsSettings(null, caFile.toString(), null, null, certificate.toString(), key.toString(), keyPassword,
                null, null, null, null, null);
    }

    /** A TLS server on a free local port that answers one byte; with {@code needClientAuth} it requires a client certificate. */
    private SSLServerSocket server(Path certificates, boolean needClientAuth) throws Exception {
        TlsSettings settings = mutual(certificates.resolve("ca.crt"), certificates.resolve("tls.crt"),
                certificates.resolve("tls.key"), null);
        SSLContext context = TlsContexts.sslContext(settings);
        SSLServerSocket socket = (SSLServerSocket) context.getServerSocketFactory()
                .createServerSocket(0, 5, InetAddress.getLoopbackAddress());
        socket.setNeedClientAuth(needClientAuth);
        executor.submit(() -> {
            try (SSLSocket accepted = (SSLSocket) socket.accept()) {
                accepted.startHandshake();
                OutputStream out = accepted.getOutputStream();
                out.write(42);
                out.flush();
                accepted.getInputStream().read();
            } catch (IOException e) {
                // the client refused the handshake
            }
            return null;
        });
        return socket;
    }

    private static int talk(SSLSocketFactory factory, String host, int port) throws IOException {
        try (SSLSocket socket = (SSLSocket) factory.createSocket(host, port)) {
            InputStream in = socket.getInputStream();
            int answer = in.read();
            socket.getOutputStream().write(1);
            return answer;
        }
    }

    @Test
    void trustsTheConfiguredCaFromPem() throws Exception {
        try (SSLServerSocket socket = server(server, false)) {
            SSLContext context = TlsContexts.sslContext(trust(server.resolve("ca.crt")));
            assertThat(talk(context.getSocketFactory(), "localhost", socket.getLocalPort())).isEqualTo(42);
        }
    }

    @Test
    void refusesAServerCertificateOfAnotherCa() throws Exception {
        Path other = otherCa.writeCa(dir.resolve("other-ca.crt"));
        try (SSLServerSocket socket = server(server, false)) {
            SSLContext context = TlsContexts.sslContext(trust(other));
            assertThatThrownBy(() -> talk(context.getSocketFactory(), "localhost", socket.getLocalPort()))
                    .isInstanceOf(SSLHandshakeException.class);
        }
    }

    @Test
    void presentsTheClientCertificateForMutualTls() throws Exception {
        try (SSLServerSocket socket = server(server, true)) {
            SSLContext withoutCertificate = TlsContexts.sslContext(trust(server.resolve("ca.crt")));
            assertThatThrownBy(() -> talk(withoutCertificate.getSocketFactory(), "localhost", socket.getLocalPort()))
                    .isInstanceOf(IOException.class);
        }
        try (SSLServerSocket socket = server(server, true)) {
            SSLContext context = TlsContexts.sslContext(mutual(client.resolve("ca.crt"), client.resolve("tls.crt"),
                    client.resolve("tls.key"), null));
            assertThat(talk(context.getSocketFactory(), "localhost", socket.getLocalPort())).isEqualTo(42);
        }
    }

    @Test
    void readsPkcs12StoresAndEncryptedPemKeys() throws Exception {
        Issued issued = ca.client("omb-p12", Duration.ofDays(60));
        Path truststore = ca.writeTruststore(dir.resolve("truststore.p12"), "trust-pass");
        Path keystore = issued.writeKeystore(dir.resolve("client.p12"), "key-pass");
        TlsSettings pkcs12 = new TlsSettings(null, null, truststore.toString(), "trust-pass", null, null, null,
                keystore.toString(), "key-pass", null, null, null);
        try (SSLServerSocket socket = server(server, true)) {
            assertThat(talk(TlsContexts.sslContext(pkcs12).getSocketFactory(), "localhost", socket.getLocalPort()))
                    .isEqualTo(42);
        }
        Path encrypted = issued.writeEncryptedKey(dir.resolve("encrypted.key"), "pem-pass");
        Path certificate = issued.writePem(dir.resolve("issued")).resolve("tls.crt");
        try (SSLServerSocket socket = server(server, true)) {
            SSLContext context = TlsContexts.sslContext(mutual(server.resolve("ca.crt"), certificate, encrypted, "pem-pass"));
            assertThat(talk(context.getSocketFactory(), "localhost", socket.getLocalPort())).isEqualTo(42);
        }
    }

    @Test
    void verifiesTheHostNameUnlessSwitchedOff() throws Exception {
        Path other = ca.server("mq.example", List.of("mq.example"), Duration.ofDays(30)).writePem(dir.resolve("wrong-name"));
        try (SSLServerSocket socket = server(other, false)) {
            SSLSocketFactory factory = TlsContexts.socketFactory(trust(other.resolve("ca.crt")));
            assertThatThrownBy(() -> talk(factory, "localhost", socket.getLocalPort()))
                    .isInstanceOf(SSLHandshakeException.class)
                    .hasMessageContaining("localhost");
        }
        TlsSettings noVerification = new TlsSettings(null, other.resolve("ca.crt").toString(), null, null, null, null,
                null, null, null, false, null, null);
        try (SSLServerSocket socket = server(other, false)) {
            assertThat(talk(TlsContexts.socketFactory(noVerification), "localhost", socket.getLocalPort())).isEqualTo(42);
        }
        // Layered over a plain socket, as the IBM MQ client does it.
        try (SSLServerSocket socket = server(other, false);
                java.net.Socket plain = new java.net.Socket("localhost", socket.getLocalPort())) {
            SSLSocket layered = (SSLSocket) TlsContexts.socketFactory(trust(other.resolve("ca.crt")))
                    .createSocket(plain, "localhost", socket.getLocalPort(), true);
            assertThatThrownBy(layered::startHandshake).isInstanceOf(SSLHandshakeException.class);
        }
    }

    @Test
    void explainsUnreadableFilesAndWrongPasswords() throws Exception {
        Path missing = dir.resolve("missing.crt");
        assertThatThrownBy(() -> TlsContexts.sslContext(trust(missing)))
                .isInstanceOf(TlsException.class)
                .hasMessage("tls.ca: cannot read " + missing + " (file not found)");
        Path garbage = Files.writeString(dir.resolve("garbage.crt"), "not a certificate");
        assertThatThrownBy(() -> TlsContexts.sslContext(trust(garbage)))
                .isInstanceOf(TlsException.class)
                .hasMessage("tls.ca: " + garbage + " contains no PEM certificate");
        Path truststore = ca.writeTruststore(dir.resolve("t2.p12"), "right");
        TlsSettings wrongPassword = new TlsSettings(null, null, truststore.toString(), "wrong", null, null, null, null,
                null, null, null, null);
        assertThatThrownBy(() -> TlsContexts.sslContext(wrongPassword))
                .isInstanceOf(TlsException.class)
                .hasMessage("tls.truststore: cannot open " + truststore + " (wrong truststore-password or not a PKCS12 file)");
    }

    @Test
    void listsTheLoadedCertificatesForTheExpiryMetric() {
        TlsContexts.Certificates certificates = TlsContexts.certificates(mutual(client.resolve("ca.crt"),
                client.resolve("tls.crt"), client.resolve("tls.key"), null));
        assertThat(certificates.trusted()).extracting(c -> c.getSubjectX500Principal().getName())
                .containsExactly("CN=OMB Test CA");
        assertThat(certificates.client()).extracting(c -> c.getSubjectX500Principal().getName())
                .first().asString().contains("CN=omb");
        assertThat(TlsContexts.certificates(trust(server.resolve("ca.crt"))).client()).isEmpty();
    }

    // T-159
    @Test
    void offersOnlyTls12And13() {
        SSLContext context = TlsContexts.sslContext(trust(server.resolve("ca.crt")));
        assertThat(context.getDefaultSSLParameters().getProtocols()).containsOnly("TLSv1.3", "TLSv1.2");
    }

    // T-159
    @Test
    void warnsWhenHostNameVerificationIsOff() {
        ch.qos.logback.classic.Logger logger =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(TlsContexts.class);
        ch.qos.logback.core.read.ListAppender<ch.qos.logback.classic.spi.ILoggingEvent> lines =
                new ch.qos.logback.core.read.ListAppender<>();
        lines.start();
        logger.addAppender(lines);
        try {
            TlsContexts.sslContext(trust(server.resolve("ca.crt")));
            assertThat(lines.list).isEmpty();
            TlsContexts.sslContext(new TlsSettings(null, server.resolve("ca.crt").toString(), null, null, null, null, null, null,
                    null, false, null, null));
            assertThat(lines.list).singleElement().satisfies(e -> {
                assertThat(e.getLevel().toString()).isEqualTo("WARN");
                assertThat(e.getFormattedMessage()).isEqualTo("TLS with verify-hostname: false: any certificate"
                        + " of the trusted CA is accepted, whatever host it names. Use it only while the server"
                        + " certificate lacks the host name.");
            });
        } finally {
            logger.detachAppender(lines);
        }
    }
}
