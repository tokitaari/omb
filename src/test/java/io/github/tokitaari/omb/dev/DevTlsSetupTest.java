package io.github.tokitaari.omb.dev;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import io.github.tokitaari.omb.config.ConfigCodec;
import io.github.tokitaari.omb.config.ConfigFormat;
import io.github.tokitaari.omb.config.ConfigRules;
import io.github.tokitaari.omb.config.IbmMqConnection;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.config.RabbitMqConnection;
import io.github.tokitaari.omb.config.TlsSettings;
import io.github.tokitaari.omb.tls.TlsContexts;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;
import org.yaml.snakeyaml.Yaml;

/**
 * The local TLS setup fits together: {@code dev/tls/generate-certs.sh} creates a CA, server
 * certificates for the TLS brokers and a client certificate that the bridge can read, the compose
 * profile {@code tls} mounts them where the brokers expect them, and {@code config/dev-tls.yml}
 * uses them. See docs/testing/test-catalog.md (T-93).
 */
class DevTlsSetupTest {

    private static final Path SCRIPT = Path.of("dev/tls/generate-certs.sh");

    @TempDir
    static Path certs;

    static String firstRun;

    private static Process run(Path dir, String... args) throws IOException {
        List<String> command = new ArrayList<>(List.of("bash", SCRIPT.toString()));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("OMB_DEV_TLS_DIR", dir.toString());
        return builder.start();
    }

    private static String output(Process process) throws Exception {
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
        assertThat(process.exitValue()).as(output).isZero();
        return output;
    }

    @BeforeAll
    static void generate() throws Exception {
        firstRun = output(run(certs.resolve("certs")));
    }

    private static Path file(String name) {
        return certs.resolve("certs").resolve(name);
    }

    private static TlsSettings pem(String ca, String certificate, String key) {
        return new TlsSettings(null, file(ca).toString(), null, null, certificate == null ? null : file(certificate).toString(),
                key == null ? null : file(key).toString(), null, null, null, null, null, null);
    }

    @Test
    void scriptCreatesCaServerAndClientCertificatesThatTheBridgeReads() {
        assertThat(firstRun).contains("docker compose --profile tls up -d");
        for (String dir : List.of("rabbitmq", "ibmmq", "client")) {
            assertThat(file(dir + "/tls.crt")).isRegularFile();
            assertThat(file(dir + "/tls.key")).isRegularFile();
            assertThat(file(dir + "/ca.crt")).hasSameTextualContentAs(file("ca.crt"));
        }
        TlsContexts.Certificates client = TlsContexts.certificates(pem("ca.crt", "client/tls.crt", "client/tls.key"));
        assertThat(client.trusted()).singleElement()
                .satisfies(ca -> assertThat(ca.getSubjectX500Principal().getName()).isEqualTo("CN=OMB Dev CA"));
        assertThat(client.client()).singleElement()
                .satisfies(c -> assertThat(c.getSubjectX500Principal().getName()).startsWith("CN=omb-bridge"));
        TlsSettings pkcs12 = new TlsSettings(null, file("ca.crt").toString(), null, null, null, null, null,
                file("client.p12").toString(), "omb-dev-store", null, null, null);
        assertThat(TlsContexts.certificates(pkcs12).client()).hasSize(1);
        assertThat(TlsContexts.sslContext(pkcs12)).isNotNull();
    }

    @Test
    void serverCertificatesNameTheHostsAndTheIbmMqPeerName() throws Exception {
        for (String dir : List.of("rabbitmq", "ibmmq")) {
            X509Certificate server = TlsContexts.certificates(pem(dir + "/tls.crt", null, null)).trusted().get(0);
            List<String> names = server.getSubjectAlternativeNames().stream().map(n -> String.valueOf(n.get(1))).toList();
            assertThat(names).contains("localhost", "127.0.0.1", dir + "-tls");
            server.verify(TlsContexts.certificates(pem("ca.crt", null, null)).trusted().get(0).getPublicKey());
        }
        X509Certificate ibmmq = TlsContexts.certificates(pem("ibmmq/tls.crt", null, null)).trusted().get(0);
        assertThat(ibmmq.getSubjectX500Principal().getName()).startsWith("CN=ibmmq-tls");
    }

    @Test
    void secondRunKeepsTheCertificatesAndForceReplacesThem() throws Exception {
        String ca = Files.readString(file("ca.crt"));
        assertThat(output(run(certs.resolve("certs")))).contains("Certificates exist");
        assertThat(Files.readString(file("ca.crt"))).isEqualTo(ca);

        Path other = certs.resolve("other");
        output(run(other));
        String first = Files.readString(other.resolve("ca.crt"));
        output(run(other, "--force"));
        assertThat(Files.readString(other.resolve("ca.crt"))).isNotEqualTo(first);
    }

    @Test
    @SuppressWarnings("unchecked")
    void composeProfileTlsMountsTheGeneratedCertificates() throws IOException {
        Map<String, Object> services;
        try (Reader reader = Files.newBufferedReader(Path.of("docker-compose.yml"))) {
            services = (Map<String, Object>) ((Map<String, Object>) new Yaml().load(reader)).get("services");
        }
        Map<String, Object> rabbit = (Map<String, Object>) services.get("rabbitmq-tls");
        Map<String, Object> mq = (Map<String, Object>) services.get("ibmmq-tls");
        assertThat((List<String>) rabbit.get("profiles")).containsExactly("tls");
        assertThat((List<String>) mq.get("profiles")).containsExactly("tls");
        assertThat((List<String>) rabbit.get("volumes")).contains("./dev/tls/certs/rabbitmq:/etc/omb-tls:ro");
        assertThat((List<String>) mq.get("volumes")).contains("./dev/tls/certs/ibmmq:/etc/mqm/pki/keys/default:ro");
        assertThat(mq.get("platform")).isEqualTo("linux/amd64");
        assertThat((List<String>) rabbit.get("ports")).contains("5671:5671");
        assertThat((List<String>) mq.get("ports")).contains("1415:1414");

        String conf = Files.readString(Path.of("dev/tls/rabbitmq-tls.conf"));
        assertThat(conf).contains("ssl_options.cacertfile = /etc/omb-tls/ca.crt", "ssl_options.certfile = /etc/omb-tls/tls.crt",
                "ssl_options.keyfile = /etc/omb-tls/tls.key", "ssl_options.fail_if_no_peer_cert = true",
                "listeners.tcp = none");
        String definitions = Files.readString(Path.of("dev/tls/rabbitmq-definitions.json"));
        assertThat(definitions).contains("\"name\": \"omb\"", "\"name\": \"tls.in\"", "\"name\": \"tls.out\"");
        assertThat(Files.readString(Path.of(".gitignore"))).contains("dev/tls/certs/");
    }

    @Test
    void devTlsConfigurationUsesTheGeneratedFilesAndPassesTheEditorRules() throws IOException {
        ConfigCodec.Result read = new ConfigCodec().read(Files.readString(Path.of("config/dev-tls.yml")), ConfigFormat.YAML);
        assertThat(read.errors()).isEmpty();
        OmbProperties config = read.config();
        RabbitMqConnection rabbit = config.rabbitmq().connections().get("secure");
        IbmMqConnection mq = config.ibmmq().connections().get("secure");
        assertThat(rabbit.port()).isEqualTo(5671);
        assertThat(rabbit.tls().mutual()).isTrue();
        assertThat(mq.connName()).isEqualTo("localhost(1415)");
        assertThat(mq.tls().peerName()).isEqualTo("CN=ibmmq-tls");
        assertThat(config.routes()).extracting(r -> r.id()).containsExactly("secure-mq-to-rabbit", "secure-rabbit-to-mq");

        // With the files at the paths the configuration names, the rules of the editor accept it.
        String relocated = Files.readString(Path.of("config/dev-tls.yml"))
                .replace("dev/tls/certs/", certs.resolve("certs") + "/");
        OmbProperties moved = new ConfigCodec().read(relocated, ConfigFormat.YAML).config();
        MockEnvironment environment = new MockEnvironment()
                .withProperty("OMB_RABBITMQ_SECURE_PASSWORD", "omb-secret")
                .withProperty("OMB_IBMMQ_SECURE_PASSWORD", "omb-secret");
        assertThat(new ConfigRules(environment).check(moved)).isEmpty();
    }
}
