package io.github.tokitaari.omb.tls;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

import io.github.tokitaari.omb.config.TlsSettings;
import io.github.tokitaari.omb.support.TestCertificates;
import io.github.tokitaari.omb.support.TestCertificates.Authority;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Readable explanations of TLS failures for the connection test. They come from the exceptions of
 * real TLS handshakes against a local server, and from IBM MQ reason codes. See
 * docs/testing/test-catalog.md (T-95).
 */
class TlsErrorsTest {

    @TempDir
    static Path dir;

    static Authority ca;
    static Path server;

    @BeforeAll
    static void certificates() {
        ca = TestCertificates.authority("OMB Test CA", Duration.ofDays(365));
        server = ca.server("localhost", List.of("localhost"), Duration.ofDays(30)).writePem(dir.resolve("server"));
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor();

    @AfterEach
    void stop() {
        executor.shutdownNow();
    }

    private static TlsSettings trust(Path caFile, Boolean verifyHostname) {
        return new TlsSettings(null, caFile.toString(), null, null, null, null, null, null, null, verifyHostname, null, null);
    }

    private ServerSocket tlsServer(Path certificates, boolean needClientAuth) throws Exception {
        TlsSettings settings = new TlsSettings(null, certificates.resolve("ca.crt").toString(), null, null,
                certificates.resolve("tls.crt").toString(), certificates.resolve("tls.key").toString(), null, null, null,
                null, null, null);
        SSLServerSocket socket = (SSLServerSocket) TlsContexts.sslContext(settings).getServerSocketFactory()
                .createServerSocket(0, 5, InetAddress.getLoopbackAddress());
        socket.setNeedClientAuth(needClientAuth);
        serve(socket);
        return socket;
    }

    private void serve(ServerSocket socket) {
        executor.submit(() -> {
            try (Socket accepted = socket.accept()) {
                if (accepted instanceof SSLSocket ssl) {
                    ssl.startHandshake();
                }
                OutputStream out = accepted.getOutputStream();
                // What RabbitMQ answers to a protocol header it does not understand.
                out.write(new byte[] {'A', 'M', 'Q', 'P', 0, 0, 9, 1});
                out.flush();
                accepted.getInputStream().read();
            } catch (IOException e) {
                // refused by the client
            }
            return null;
        });
    }

    private static Throwable connect(SSLSocketFactory factory, int port) {
        return catchThrowable(() -> {
            try (SSLSocket socket = (SSLSocket) factory.createSocket("localhost", port)) {
                socket.startHandshake();
                socket.getInputStream().read();
                socket.getInputStream().read();
            }
        });
    }

    @Test
    void untrustedServerCertificate() throws Exception {
        Path otherCa = TestCertificates.authority("Other CA", Duration.ofDays(30)).writeCa(dir.resolve("other.crt"));
        try (ServerSocket socket = tlsServer(server, false)) {
            Throwable error = connect(TlsContexts.sslContext(trust(otherCa, null)).getSocketFactory(), socket.getLocalPort());
            assertThat(TlsErrors.explain(error)).isEqualTo("TLS: the server certificate is not trusted. It is not signed"
                    + " by the certificate authority in ca or truststore.");
        }
    }

    @Test
    void expiredServerCertificate() throws Exception {
        Path expired = ca.expiredServer("localhost", List.of("localhost")).writePem(dir.resolve("expired"));
        try (ServerSocket socket = tlsServer(expired, false)) {
            Throwable error = connect(TlsContexts.sslContext(trust(expired.resolve("ca.crt"), null)).getSocketFactory(),
                    socket.getLocalPort());
            assertThat(TlsErrors.explain(error)).startsWith("TLS: the server certificate has expired");
        }
    }

    @Test
    void hostNameNotInTheCertificate() throws Exception {
        Path other = ca.server("mq.example", List.of("mq.example"), Duration.ofDays(30)).writePem(dir.resolve("other-name"));
        try (ServerSocket socket = tlsServer(other, false)) {
            Throwable error = connect(TlsContexts.socketFactory(trust(other.resolve("ca.crt"), true)), socket.getLocalPort());
            assertThat(TlsErrors.explain(error)).isEqualTo("TLS: the host name localhost is not named in the server"
                    + " certificate. Connect with a name the certificate lists, or set verify-hostname: false.");
        }
    }

    @Test
    void serverRequiresAClientCertificate() throws Exception {
        try (ServerSocket socket = tlsServer(server, true)) {
            Throwable error = connect(TlsContexts.sslContext(trust(server.resolve("ca.crt"), null)).getSocketFactory(),
                    socket.getLocalPort());
            assertThat(TlsErrors.explain(error)).isEqualTo("TLS: the server requires a client certificate it trusts."
                    + " Set certificate and private-key, or keystore, with a certificate its certificate authority signed.");
        }
    }

    @Test
    void serverWithoutTls() throws Exception {
        try (ServerSocket socket = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            serve(socket);
            Throwable error = connect(TlsContexts.sslContext(trust(server.resolve("ca.crt"), null)).getSocketFactory(),
                    socket.getLocalPort());
            assertThat(TlsErrors.explain(error)).isEqualTo("TLS: the server does not answer with TLS on this port."
                    + " Check the port (RabbitMQ uses 5671 for TLS) or switch tls off.");
        }
    }

    @Test
    void unreadableFilesKeepTheirMessage() {
        Throwable error = catchThrowable(() -> TlsContexts.sslContext(trust(dir.resolve("missing.crt"), null)));
        assertThat(TlsErrors.explain(new IllegalStateException("wrapped", error)))
                .isEqualTo("tls.ca: cannot read " + dir.resolve("missing.crt") + " (file not found)");
    }

    @Test
    void ibmMqReasonCodes() {
        assertThat(TlsErrors.explain(new RuntimeException(
                "JMSCMQ0001: IBM MQ call failed with compcode '2' ('MQCC_FAILED') reason '2397' ('MQRC_JSSE_ERROR')."),
                true)).isEqualTo("IBM MQ (reason 2397): the TLS handshake failed. Possible causes: the channel needs TLS and"
                        + " the connection has none. Or the cipher-suite does not match the channel's CipherSpec. Or the queue"
                        + " manager does not trust the client certificate. The queue manager's error log names the cause.");
        assertThat(TlsErrors.explain(new RuntimeException("reason '2398' ('MQRC_SSL_PEER_NAME_MISMATCH')"), true))
                .isEqualTo("IBM MQ (reason 2398): the queue manager's certificate does not match peer-name.");
        assertThat(TlsErrors.explain(new RuntimeException("reason '2393' ('MQRC_SSL_INITIALIZATION_ERROR')"), true))
                .startsWith("IBM MQ (reason 2393): TLS did not start.");
        assertThat(TlsErrors.explain(new RuntimeException("reason '2059' ('MQRC_Q_MGR_NOT_AVAILABLE')",
                new RuntimeException("AMQ9503: Channel negotiation failed. [3=OMB.MTLS.SVRCONN]")), true))
                .startsWith("IBM MQ (AMQ9503): the queue manager ended the channel negotiation.");
        // The same text without IBM MQ is not explained.
        assertThat(TlsErrors.explain(new RuntimeException("queue not found"), true)).isNull();
        assertThat(TlsErrors.explain(new RuntimeException("reason '2035'"))).isNull();
    }
}
