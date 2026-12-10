package io.github.tokitaari.omb.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.util.List;
import java.util.Map;

import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * Named RabbitMQ and IBM MQ connections ({@code omb.rabbitmq.connections.<name>},
 * {@code omb.ibmmq.connections.<name>}): the model, reading and writing, the rules for runtime
 * editing and the JSON schema. Endpoints without a connection keep using the connection from the
 * deployment settings, named {@code default}. See docs/testing/test-catalog.md (T-83).
 */
class NamedConnectionConfigTest {

    private static final String CONFIG = """
            omb:
              rabbitmq:
                connections:
                  partner:
                    host: rmq.partner.local
                    port: 5671
                    virtual-host: orders
                    username: omb
                    password: ${OMB_RABBITMQ_PARTNER_PASSWORD}
              ibmmq:
                connections:
                  central:
                    queue-manager: QM2
                    channel: DEV.APP.SVRCONN
                    conn-name: mq2(1414)
                    user: app
                    password: ${OMB_IBMMQ_CENTRAL_PASSWORD}
              routes:
                - id: r
                  source: {type: ibmmq, connection: central, queue: IN}
                  target: {type: rabbitmq, connection: partner, queue: out}
                  redelivery: {max-redeliveries: 3}
                  dead-letter: {type: rabbitmq, connection: default, queue: dlq}
                - id: legacy
                  source: {type: ibmmq, queue: IN2}
                  target: {type: rabbitmq, queue: out2}
            """;

    private final ConfigCodec codec = new ConfigCodec();

    private static EndpointDefinition endpoint(EndpointType type, String connection) {
        return new EndpointDefinition(type, "q", null, null, null, connection, null, null, null);
    }

    private static OmbProperties config(EndpointDefinition source, Map<String, RabbitMqConnection> rabbitmq,
            Map<String, IbmMqConnection> ibmmq) {
        EndpointDefinition target = endpoint(EndpointType.RABBITMQ, null);
        return new OmbProperties(List.of(new BridgeRouteDefinition("r", source, target, null, null, null, null)),
                Map.of(), Map.of(), new RabbitMqConnections(rabbitmq), new IbmMqConnections(ibmmq));
    }

    private static RabbitMqConnection rabbit(String password) {
        return new RabbitMqConnection("rmq", null, null, "omb", password);
    }

    private static IbmMqConnection mq(String password) {
        return new IbmMqConnection("QM2", "DEV.APP.SVRCONN", "mq2(1414)", "app", password);
    }

    // ---- model ----------------------------------------------------------------------------

    @Test
    void rabbitMqConnectionNeedsHostAndUserAndHasDefaults() {
        RabbitMqConnection connection = new RabbitMqConnection("rmq", null, null, "omb", null);
        assertThat(connection.port()).isEqualTo(5672);
        assertThat(connection.virtualHost()).isEqualTo("/");
        assertThat(connection.password()).isEmpty();
        assertThatThrownBy(() -> new RabbitMqConnection(" ", null, null, "omb", null))
                .hasMessage("rabbitmq connection requires a host");
        assertThatThrownBy(() -> new RabbitMqConnection("rmq", null, null, null, null))
                .hasMessage("rabbitmq connection requires a username");
        assertThatThrownBy(() -> new RabbitMqConnection("rmq", 0, null, "omb", null))
                .hasMessage("rabbitmq port must be between 1 and 65535");
    }

    @Test
    void ibmMqConnectionNeedsQueueManagerChannelAndConnName() {
        IbmMqConnection connection = new IbmMqConnection("QM2", "CH", "mq2(1414)", null, null);
        assertThat(connection.password()).isEmpty();
        assertThatThrownBy(() -> new IbmMqConnection(null, "CH", "mq2(1414)", null, null))
                .hasMessage("ibmmq connection requires a queue-manager");
        assertThatThrownBy(() -> new IbmMqConnection("QM2", "", "mq2(1414)", null, null))
                .hasMessage("ibmmq connection requires a channel");
        assertThatThrownBy(() -> new IbmMqConnection("QM2", "CH", null, null, null))
                .hasMessage("ibmmq connection requires a conn-name");
    }

    @Test
    void connectionsNeverPrintTheirPassword() {
        assertThat(rabbit("s3cret").toString()).doesNotContain("s3cret").contains("rmq");
        assertThat(mq("s3cret").toString()).doesNotContain("s3cret").contains("QM2");
    }

    @Test
    void endpointsWithoutConnectionUseTheDefaultConnection() {
        assertThat(NamedConnections.nameOf(endpoint(EndpointType.RABBITMQ, null))).isEqualTo("default");
        assertThat(NamedConnections.nameOf(endpoint(EndpointType.IBMMQ, " "))).isEqualTo("default");
        assertThat(NamedConnections.nameOf(endpoint(EndpointType.IBMMQ, "central"))).isEqualTo("central");
        assertThat(config(endpoint(EndpointType.IBMMQ, null), Map.of(), Map.of()).routes()).hasSize(1);
        assertThat(config(endpoint(EndpointType.IBMMQ, "default"), Map.of(), Map.of()).routes()).hasSize(1);
    }

    @Test
    void routesMustReferenceADefinedConnection() {
        assertThatThrownBy(() -> config(endpoint(EndpointType.RABBITMQ, "partner"), Map.of(), Map.of()))
                .hasMessage("route 'r' references unknown rabbitmq connection 'partner'"
                        + " (define it under omb.rabbitmq.connections.partner)");
        assertThatThrownBy(() -> config(endpoint(EndpointType.IBMMQ, "central"), Map.of(), Map.of()))
                .hasMessage("route 'r' references unknown ibmmq connection 'central'"
                        + " (define it under omb.ibmmq.connections.central)");
        // A RabbitMQ connection of the same name does not count for IBM MQ.
        assertThatThrownBy(() -> config(endpoint(EndpointType.IBMMQ, "partner"), Map.of("partner", rabbit("")), Map.of()))
                .hasMessageContaining("unknown ibmmq connection 'partner'");
        assertThat(config(endpoint(EndpointType.RABBITMQ, "partner"), Map.of("partner", rabbit("")), Map.of())
                .rabbitmq().connections()).containsKey("partner");
        assertThat(config(endpoint(EndpointType.IBMMQ, "central"), Map.of(), Map.of("central", mq("")))
                .ibmmq().connections()).containsKey("central");
    }

    @Test
    void theNameDefaultIsReservedAndNamesAreSimple() {
        assertThatThrownBy(() -> config(endpoint(EndpointType.RABBITMQ, null), Map.of("default", rabbit("")), Map.of()))
                .hasMessage("omb.rabbitmq.connections.default: the name 'default' is reserved for the connection"
                        + " from the deployment settings (spring.rabbitmq.*)");
        assertThatThrownBy(() -> config(endpoint(EndpointType.RABBITMQ, null), Map.of(), Map.of("default", mq(""))))
                .hasMessage("omb.ibmmq.connections.default: the name 'default' is reserved for the connection"
                        + " from the deployment settings (omb.ibmmq.*)");
        assertThatThrownBy(() -> config(endpoint(EndpointType.RABBITMQ, null), Map.of("a b", rabbit("")), Map.of()))
                .hasMessage("omb.rabbitmq.connections.a b: use only letters, digits, '-' and '_' (at most 50)");
        assertThatThrownBy(() -> config(endpoint(EndpointType.RABBITMQ, null), Map.of(), Map.of("q.m", mq(""))))
                .hasMessage("omb.ibmmq.connections.q.m: use only letters, digits, '-' and '_' (at most 50)");
    }

    @Test
    void configurationsWithoutNamedConnectionsStayAsTheyWere() {
        OmbProperties legacy = new OmbProperties(List.of(), Map.of());
        assertThat(legacy.rabbitmq().connections()).isEmpty();
        assertThat(legacy.ibmmq().connections()).isEmpty();
    }

    // ---- reading and writing ----------------------------------------------------------------

    @Test
    void readsAndWritesNamedConnectionsInYamlAndJson() {
        ConfigCodec.Result read = codec.read(CONFIG, ConfigFormat.YAML);
        assertThat(read.errors()).isEmpty();
        OmbProperties config = read.config();
        assertThat(config.rabbitmq().connections().get("partner"))
                .isEqualTo(new RabbitMqConnection("rmq.partner.local", 5671, "orders", "omb",
                        "${OMB_RABBITMQ_PARTNER_PASSWORD}"));
        assertThat(config.ibmmq().connections().get("central"))
                .isEqualTo(new IbmMqConnection("QM2", "DEV.APP.SVRCONN", "mq2(1414)", "app",
                        "${OMB_IBMMQ_CENTRAL_PASSWORD}"));
        assertThat(config.routes().get(0).source().connection()).isEqualTo("central");
        assertThat(config.routes().get(1).source().connection()).isNull();

        for (ConfigFormat format : ConfigFormat.values()) {
            String written = codec.write(config, format);
            assertThat(codec.read(written, format).config()).isEqualTo(config);
        }
        String yaml = codec.write(config, ConfigFormat.YAML);
        assertThat(yaml).contains("rabbitmq:\n    connections:\n      partner:", "virtual-host: orders",
                "ibmmq:\n    connections:\n      central:", "conn-name: mq2(1414)");
    }

    @Test
    void writesDefaultsOnlyWhenTheyDiffer() {
        OmbProperties config = config(endpoint(EndpointType.RABBITMQ, "p"),
                Map.of("p", new RabbitMqConnection("rmq", null, null, "omb", null)), Map.of());
        assertThat(codec.write(config, ConfigFormat.YAML)).doesNotContain("port", "virtual-host", "password");
        assertThat(codec.write(new OmbProperties(List.of(), Map.of()), ConfigFormat.YAML))
                .doesNotContain("rabbitmq", "ibmmq");
    }

    @Test
    void reportsUnknownConnectionSettingsWithTheirPath() {
        ConfigCodec.Result read = codec.read("omb: {rabbitmq: {connections: {p: {host: h, username: u, vhost: x}}}}",
                ConfigFormat.YAML);
        assertThat(read.errors()).singleElement().asString()
                .startsWith("omb.rabbitmq.connections.p.vhost: unknown setting");
        // The deployment settings of the default connection are not part of the route configuration.
        assertThat(codec.read("omb: {ibmmq: {queue-manager: QM1}}", ConfigFormat.YAML).errors())
                .singleElement().asString().startsWith("omb.ibmmq.queue-manager: unknown setting (allowed: connections)");
    }

    @Test
    void seedingTakesTheNamedConnectionsButNotTheDefaultConnection() {
        ConfigCodec.Result seed = codec.readSeed("""
                spring:
                  rabbitmq: {host: rabbitmq}
                omb:
                  rabbitmq:
                    confirm-timeout: 10s
                    connections:
                      partner: {host: rmq, username: omb, password: "${P}"}
                  ibmmq:
                    queue-manager: QM1
                    channel: DEV.APP.SVRCONN
                    conn-name: ibmmq(1414)
                    connections:
                      central: {queue-manager: QM2, channel: CH, conn-name: "mq2(1414)"}
                  routes: []
                """);
        assertThat(seed.errors()).isEmpty();
        assertThat(seed.config().rabbitmq().connections()).containsOnlyKeys("partner");
        assertThat(seed.config().ibmmq().connections()).containsOnlyKeys("central");
    }

    // ---- rules for runtime editing -----------------------------------------------------------

    private final MockEnvironment environment = new MockEnvironment()
            .withProperty("OMB_RABBITMQ_PARTNER_PASSWORD", "rabbit-secret")
            .withProperty("OMB_IBMMQ_CENTRAL_PASSWORD", "mq-secret");
    private final ConfigRules rules = new ConfigRules(environment);

    private static OmbProperties withPasswords(String rabbitPassword, String mqPassword) {
        return new OmbProperties(List.of(), Map.of(), Map.of(),
                new RabbitMqConnections(Map.of("partner", rabbit(rabbitPassword))),
                new IbmMqConnections(Map.of("central", mq(mqPassword))));
    }

    @Test
    void passwordsMustBeReferencesToExistingVariables() {
        assertThat(rules.check(withPasswords("${OMB_RABBITMQ_PARTNER_PASSWORD}", "${OMB_IBMMQ_CENTRAL_PASSWORD}")))
                .isEmpty();
        assertThat(rules.check(withPasswords(null, null))).isEmpty();
        assertThat(rules.check(withPasswords("s3cret", "s3cret"))).containsExactly(
                "omb.rabbitmq.connections.partner.password: write a reference such as ${OMB_RABBITMQ_PARTNER_PASSWORD}"
                        + " and put the password into the Kubernetes Secret, not the password itself",
                "omb.ibmmq.connections.central.password: write a reference such as ${OMB_IBMMQ_CENTRAL_PASSWORD}"
                        + " and put the password into the Kubernetes Secret, not the password itself");
        assertThat(rules.check(withPasswords("${NOPE}", "${NOPE}"))).containsExactly(
                "omb.rabbitmq.connections.partner.password: variable NOPE is not set",
                "omb.ibmmq.connections.central.password: variable NOPE is not set");
    }

    @Test
    void placeholdersAreRefusedOutsidePasswords() {
        OmbProperties config = new OmbProperties(List.of(), Map.of(), Map.of(),
                new RabbitMqConnections(Map.of("p", new RabbitMqConnection("${HOST}", null, "${VH}", "${U}", null))),
                new IbmMqConnections(Map.of("c", new IbmMqConnection("${QM}", "${CH}", "${CONN}", "${U}", null))));
        assertThat(rules.check(config)).containsExactlyInAnyOrder(
                "omb.rabbitmq.connections.p.host: placeholders such as ${...} are only resolved in password and connection-string",
                "omb.rabbitmq.connections.p.virtual-host: placeholders such as ${...} are only resolved in password and connection-string",
                "omb.rabbitmq.connections.p.username: placeholders such as ${...} are only resolved in password and connection-string",
                "omb.ibmmq.connections.c.queue-manager: placeholders such as ${...} are only resolved in password and connection-string",
                "omb.ibmmq.connections.c.channel: placeholders such as ${...} are only resolved in password and connection-string",
                "omb.ibmmq.connections.c.conn-name: placeholders such as ${...} are only resolved in password and connection-string",
                "omb.ibmmq.connections.c.user: placeholders such as ${...} are only resolved in password and connection-string");
    }

    @Test
    void resolvesAndMasksPasswords() {
        OmbProperties resolved = rules.resolve(
                withPasswords("${OMB_RABBITMQ_PARTNER_PASSWORD}", "${OMB_IBMMQ_CENTRAL_PASSWORD}"));
        assertThat(resolved.rabbitmq().connections().get("partner").password()).isEqualTo("rabbit-secret");
        assertThat(resolved.ibmmq().connections().get("central").password()).isEqualTo("mq-secret");

        OmbProperties masked = ConfigRules.maskPasswords(withPasswords("plain", "${X}"));
        assertThat(masked.rabbitmq().connections().get("partner").password()).isEqualTo("******");
        assertThat(masked.ibmmq().connections().get("central").password()).isEqualTo("${X}");
    }

    // ---- JSON schema ------------------------------------------------------------------------

    private static Schema schema() throws Exception {
        try (InputStream in = NamedConnectionConfigTest.class.getResourceAsStream("/config-schema/omb-config.schema.json")) {
            return SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(in);
        }
    }

    @Test
    void schemaAcceptsNamedConnectionsAndChecksThem() throws Exception {
        Schema schema = schema();
        assertThat(schema.validate(CONFIG, InputFormat.YAML)).isEmpty();
        assertThat(schema.validate(codec.write(codec.read(CONFIG, ConfigFormat.YAML).config(), ConfigFormat.JSON),
                InputFormat.JSON)).isEmpty();
        // Missing required settings, unknown settings, a wrong port and an invalid name.
        assertThat(schema.validate("omb: {rabbitmq: {connections: {p: {username: u}}}}", InputFormat.YAML)).isNotEmpty();
        assertThat(schema.validate("omb: {rabbitmq: {connections: {p: {host: h, username: u, vhost: x}}}}",
                InputFormat.YAML)).isNotEmpty();
        assertThat(schema.validate("omb: {rabbitmq: {connections: {p: {host: h, username: u, port: 0}}}}",
                InputFormat.YAML)).isNotEmpty();
        assertThat(schema.validate("omb: {ibmmq: {connections: {c: {queue-manager: QM2, channel: CH}}}}",
                InputFormat.YAML)).isNotEmpty();
        assertThat(schema.validate("omb: {ibmmq: {connections: {'a b': {queue-manager: QM2, channel: CH, conn-name: x}}}}",
                InputFormat.YAML)).isNotEmpty();
        assertThat(schema.validate("omb: {ibmmq: {queue-manager: QM1}}", InputFormat.YAML)).isNotEmpty();
    }
}
