package io.github.tokitaari.omb.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

/**
 * TLS settings of RabbitMQ and IBM MQ connections ({@code tls} under a named connection). The tests
 * cover the model and its rules, read and write, the rules for runtime editing, and the JSON schema.
 * Connections without {@code tls} stay without encryption. See docs/testing/test-catalog.md (T-87).
 */
class TlsConfigTest {

    private static final String CONFIG = """
            omb:
              rabbitmq:
                connections:
                  partner:
                    host: rmq.partner.local
                    port: 5671
                    username: omb
                    password: ${OMB_RABBITMQ_PARTNER_PASSWORD}
                    tls:
                      ca: /etc/omb/tls/partner/ca.crt
                      certificate: /etc/omb/tls/partner/tls.crt
                      private-key: /etc/omb/tls/partner/tls.key
              ibmmq:
                connections:
                  central:
                    queue-manager: QM2
                    channel: DEV.APP.SVRCONN
                    conn-name: mq2(1414)
                    tls:
                      truststore: /etc/omb/tls/central/truststore.p12
                      truststore-password: ${OMB_TLS_CENTRAL_TRUSTSTORE_PASSWORD}
                      keystore: /etc/omb/tls/central/client.p12
                      keystore-password: ${OMB_TLS_CENTRAL_KEYSTORE_PASSWORD}
                      verify-hostname: false
                      cipher-suite: TLS_AES_256_GCM_SHA384
                      peer-name: CN=qm2.example
              routes:
                - id: r
                  source: {type: ibmmq, connection: central, queue: IN}
                  target: {type: rabbitmq, connection: partner, queue: out}
            """;

    private final ConfigCodec codec = new ConfigCodec();

    private static TlsSettings pem(String ca, String certificate, String key) {
        return new TlsSettings(null, ca, null, null, certificate, key, null, null, null, null, null, null);
    }

    private static TlsSettings ibm(String cipherSuite) {
        return new TlsSettings(null, "/ca.crt", null, null, null, null, null, null, null, null, cipherSuite, null);
    }

    // ---- model ------------------------------------------------------------------------------

    @Test
    void aTlsBlockSwitchesTlsOnWithHostnameVerification() {
        TlsSettings tls = pem("/ca.crt", null, null);
        assertThat(tls.enabled()).isTrue();
        assertThat(tls.verifyHostname()).isTrue();
        assertThat(tls.mutual()).isFalse();
        assertThat(tls.truststorePassword()).isEmpty();
        assertThat(pem("/ca.crt", "/tls.crt", "/tls.key").mutual()).isTrue();
        TlsSettings keystore = new TlsSettings(null, "/ca.crt", null, null, null, null, null, "/k.p12", "${P}", false, null, null);
        assertThat(keystore.mutual()).isTrue();
        assertThat(keystore.verifyHostname()).isFalse();
    }

    @Test
    void tlsNeedsExactlyOneTrustSourceAndCompleteClientCredentials() {
        assertThatThrownBy(() -> pem(null, null, null))
                .hasMessage("tls needs the certificate authority to trust: set ca (PEM file) or truststore (PKCS12 file)");
        assertThatThrownBy(() -> new TlsSettings(null, "/ca.crt", "/t.p12", null, null, null, null, null, null, null, null, null))
                .hasMessage("tls: set either ca or truststore, not both");
        assertThatThrownBy(() -> pem("/ca.crt", "/tls.crt", null))
                .hasMessage("tls: certificate and private-key belong together (client certificate for mutual TLS)");
        assertThatThrownBy(() -> pem("/ca.crt", null, "/tls.key"))
                .hasMessage("tls: certificate and private-key belong together (client certificate for mutual TLS)");
        assertThatThrownBy(() -> new TlsSettings(null, "/ca.crt", null, null, "/c", "/k", null, "/k.p12", null, null, null, null))
                .hasMessage("tls: set either certificate and private-key or keystore, not both");
    }

    @Test
    void disabledTlsIsNotChecked() {
        TlsSettings off = new TlsSettings(false, null, null, null, "/tls.crt", null, null, null, null, null, null, null);
        assertThat(off.enabled()).isFalse();
    }

    @Test
    void cipherSuiteAndPeerNameAreIbmMqSettingsAndIbmMqNeedsACipherSuite() {
        assertThatThrownBy(() -> new RabbitMqConnection("rmq", 5671, null, "omb", null, ibm("TLS_AES_256_GCM_SHA384")))
                .hasMessage("rabbitmq connection: tls.cipher-suite and tls.peer-name are IBM MQ settings");
        assertThatThrownBy(() -> new IbmMqConnection("QM2", "CH", "mq(1414)", null, null, ibm(null)))
                .hasMessage("ibmmq connection with tls requires tls.cipher-suite (the CipherSpec of the channel"
                        + " as Java name, for example TLS_AES_256_GCM_SHA384)");
        assertThat(new IbmMqConnection("QM2", "CH", "mq(1414)", null, null, ibm("TLS_AES_256_GCM_SHA384")).tls().cipherSuite())
                .isEqualTo("TLS_AES_256_GCM_SHA384");
        // Without tls the connections stay as they were.
        assertThat(new RabbitMqConnection("rmq", null, null, "omb", null).tls()).isNull();
        assertThat(new IbmMqConnection("QM2", "CH", "mq(1414)", null, null).tls()).isNull();
    }

    @Test
    void connectionsShowTlsButNoPasswords() {
        TlsSettings tls = new TlsSettings(null, null, "/t.p12", "trust-secret", null, null, null, "/k.p12", "key-secret",
                null, null, null);
        RabbitMqConnection connection = new RabbitMqConnection("rmq", 5671, null, "omb", "s3cret", tls);
        assertThat(connection.toString()).contains("rmq", "tls").doesNotContain("s3cret", "trust-secret", "key-secret");
        assertThat(tls.toString()).doesNotContain("trust-secret", "key-secret");
    }

    // ---- reading and writing ----------------------------------------------------------------

    @Test
    void readsAndWritesTlsInYamlAndJson() {
        ConfigCodec.Result read = codec.read(CONFIG, ConfigFormat.YAML);
        assertThat(read.errors()).isEmpty();
        OmbProperties config = read.config();
        assertThat(config.rabbitmq().connections().get("partner").tls())
                .isEqualTo(pem("/etc/omb/tls/partner/ca.crt", "/etc/omb/tls/partner/tls.crt", "/etc/omb/tls/partner/tls.key"));
        TlsSettings central = config.ibmmq().connections().get("central").tls();
        assertThat(central.truststore()).isEqualTo("/etc/omb/tls/central/truststore.p12");
        assertThat(central.keystorePassword()).isEqualTo("${OMB_TLS_CENTRAL_KEYSTORE_PASSWORD}");
        assertThat(central.verifyHostname()).isFalse();
        assertThat(central.peerName()).isEqualTo("CN=qm2.example");

        for (ConfigFormat format : ConfigFormat.values()) {
            assertThat(codec.read(codec.write(config, format), format).config()).isEqualTo(config);
        }
        String yaml = codec.write(config, ConfigFormat.YAML);
        assertThat(yaml).contains("tls:\n          ca: /etc/omb/tls/partner/ca.crt", "verify-hostname: false",
                "cipher-suite: TLS_AES_256_GCM_SHA384");
        // Defaults (enabled, verify-hostname: true) are left out.
        assertThat(yaml).doesNotContain("enabled", "verify-hostname: true");
    }

    @Test
    void reportsUnknownTlsSettingsAndInvalidCombinationsWithTheirPath() {
        assertThat(codec.read("omb: {rabbitmq: {connections: {p: {host: h, username: u, tls: {cafile: x}}}}}",
                ConfigFormat.YAML).errors()).singleElement().asString()
                .startsWith("omb.rabbitmq.connections.p.tls.cafile: unknown setting");
        assertThat(codec.read("omb: {rabbitmq: {connections: {p: {host: h, username: u, tls: {certificate: /c}}}}}",
                ConfigFormat.YAML).errors()).singleElement().asString()
                .contains("tls needs the certificate authority to trust");
    }

    // ---- rules for runtime editing -----------------------------------------------------------

    @TempDir
    Path dir;

    private final MockEnvironment environment = new MockEnvironment()
            .withProperty("OMB_TLS_KEYSTORE_PASSWORD", "key-secret");
    private final ConfigRules rules = new ConfigRules(environment);

    private static OmbProperties rabbitWith(TlsSettings tls) {
        return new OmbProperties(List.of(), Map.of(), Map.of(),
                new RabbitMqConnections(Map.of("partner", new RabbitMqConnection("rmq", 5671, null, "omb", null, tls))),
                IbmMqConnections.NONE);
    }

    @Test
    void tlsPasswordsMustBeReferencesAndFilesMustExist() throws Exception {
        Path ca = Files.writeString(dir.resolve("ca.crt"), "x");
        Path keystore = Files.writeString(dir.resolve("client.p12"), "x");
        TlsSettings good = new TlsSettings(null, ca.toString(), null, null, null, null, null, keystore.toString(),
                "${OMB_TLS_KEYSTORE_PASSWORD}", null, null, null);
        assertThat(rules.check(rabbitWith(good))).isEmpty();

        TlsSettings plain = new TlsSettings(null, ca.toString(), null, null, null, null, null, keystore.toString(),
                "key-secret", null, null, null);
        assertThat(rules.check(rabbitWith(plain))).containsExactly(
                "omb.rabbitmq.connections.partner.tls.keystore-password: write a reference such as"
                        + " ${OMB_RABBITMQ_PARTNER_KEYSTORE_PASSWORD} and put the password into the Kubernetes Secret,"
                        + " not the password itself");

        TlsSettings missing = new TlsSettings(null, dir.resolve("nope.crt").toString(), null, null, null, null, null,
                null, null, null, null, null);
        assertThat(rules.check(rabbitWith(missing))).containsExactly(
                "omb.rabbitmq.connections.partner.tls.ca: file " + dir.resolve("nope.crt") + " does not exist or is not readable");

        TlsSettings placeholder = new TlsSettings(null, "${CA}", null, null, null, null, null, null, null, null, null, null);
        assertThat(rules.check(rabbitWith(placeholder))).contains(
                "omb.rabbitmq.connections.partner.tls.ca: placeholders such as ${...} are only resolved in password"
                        + " and connection-string");
    }

    @Test
    void resolvesAndMasksTlsPasswords() throws Exception {
        TlsSettings reference = new TlsSettings(null, "/ca.crt", null, null, null, null, null, "/k.p12",
                "${OMB_TLS_KEYSTORE_PASSWORD}", null, null, null);
        assertThat(rules.resolve(rabbitWith(reference)).rabbitmq().connections().get("partner").tls().keystorePassword())
                .isEqualTo("key-secret");
        TlsSettings plain = new TlsSettings(null, "/ca.crt", null, null, null, null, null, "/k.p12", "key-secret",
                null, null, null);
        assertThat(ConfigRules.maskPasswords(rabbitWith(plain)).rabbitmq().connections().get("partner").tls()
                .keystorePassword()).isEqualTo("******");
    }

    // ---- JSON schema ------------------------------------------------------------------------

    private static Schema schema() throws Exception {
        try (InputStream in = TlsConfigTest.class.getResourceAsStream("/config-schema/omb-config.schema.json")) {
            return SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(in);
        }
    }

    @Test
    void schemaAcceptsTlsAndRefusesUnknownSettings() throws Exception {
        Schema schema = schema();
        assertThat(schema.validate(CONFIG, InputFormat.YAML)).isEmpty();
        assertThat(schema.validate(codec.write(codec.read(CONFIG, ConfigFormat.YAML).config(), ConfigFormat.JSON),
                InputFormat.JSON)).isEmpty();
        assertThat(schema.validate("omb: {rabbitmq: {connections: {p: {host: h, username: u, tls: {cafile: x}}}}}",
                InputFormat.YAML)).isNotEmpty();
        assertThat(schema.validate("omb: {rabbitmq: {connections: {p: {host: h, username: u, tls: {verify-hostname: maybe}}}}}",
                InputFormat.YAML)).isNotEmpty();
    }
}
