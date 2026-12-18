package io.github.tokitaari.omb.configstore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import io.github.tokitaari.omb.bridge.MessagingConnections;
import io.github.tokitaari.omb.config.ConfigFormat;
import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.SecondBrokers;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.apache.camel.CamelContext;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Database mode: the tests add, change and remove named RabbitMQ and IBM MQ connections at runtime.
 * The bridge refuses plain passwords. A changed connection starts the route that uses it again on
 * the new broker. The bridge closes connections that no route uses.
 * See docs/testing/test-catalog.md (T-86).
 */
@SpringBootTest(properties = "omb.config.source=database")
@DirtiesContext
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class NamedConnectionsReloadIT {

    /** Route from the RabbitMQ connection 'partner' to the IBM MQ connection 'central' (QM2). */
    private static final String CONFIG = """
            omb:
              rabbitmq:
                connections:
                  partner: {host: %s, port: %d, username: %s, password: "%s"}
              ibmmq:
                connections:
                  central: {queue-manager: QM2, channel: DEV.APP.SVRCONN, conn-name: "%s", user: app,
                            password: "${OMB_IBMMQ_CENTRAL_PASSWORD}"}
              routes:
                - id: reload
                  source: {type: rabbitmq, connection: partner, queue: omb.nc.reload.in}
                  target: {type: ibmmq, connection: central, queue: DEV.OMB.NC.RELOAD}
            """;

    private static BrokerClient first;
    private static BrokerClient second;

    @Autowired
    ConfigService config;

    @Autowired
    MessagingConnections connections;

    @Autowired
    CamelContext camel;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
        registry.add("OMB_IBMMQ_CENTRAL_PASSWORD", () -> TestInfrastructure.MQ_APP_PASSWORD);
        registry.add("OMB_RABBITMQ_FIRST_PASSWORD", TestInfrastructure.RABBITMQ::getAdminPassword);
        registry.add("OMB_RABBITMQ_SECOND_PASSWORD", SecondBrokers.RABBITMQ_2::getAdminPassword);
    }

    @BeforeAll
    static void prepare() throws Exception {
        first = new BrokerClient();
        second = SecondBrokers.client();
        first.declareRabbitQueue("omb.nc.reload.in");
        second.declareRabbitQueue("omb.nc.reload.in");
        second.drainMq("DEV.OMB.NC.RELOAD");
        try (var db = java.sql.DriverManager.getConnection(TestInfrastructure.POSTGRES.getJdbcUrl(),
                TestInfrastructure.POSTGRES.getUsername(), TestInfrastructure.POSTGRES.getPassword());
                var sql = db.createStatement()) {
            sql.execute("DO $$ BEGIN IF to_regclass('omb_config_version') IS NOT NULL THEN "
                    + "TRUNCATE OMB_CONFIG_VERSION RESTART IDENTITY; END IF; END $$");
        }
    }

    @AfterAll
    static void cleanUp() {
        first.deleteRabbitQueue("omb.nc.reload.in");
        second.deleteRabbitQueue("omb.nc.reload.in");
        first.close();
        second.close();
    }

    private static String config(org.testcontainers.rabbitmq.RabbitMQContainer broker, String password) {
        return CONFIG.formatted(broker.getHost(), broker.getAmqpPort(), broker.getAdminUsername(), password,
                SecondBrokers.qm2ConnName());
    }

    private long rabbitComponents() {
        return camel.getComponentNames().stream().filter(n -> n.startsWith("spring-rabbitmq-partner-")).count();
    }

    @Test
    @Order(1)
    void plainPasswordsAreRefused() {
        assertThatThrownBy(() -> config.apply(config(TestInfrastructure.RABBITMQ,
                TestInfrastructure.RABBITMQ.getAdminPassword()), ConfigFormat.YAML, "test", null))
                .isInstanceOf(ConfigInvalidException.class)
                .satisfies(e -> assertThat(((ConfigInvalidException) e).errors()).contains(
                        "omb.rabbitmq.connections.partner.password: write a reference such as"
                                + " ${OMB_RABBITMQ_PARTNER_PASSWORD} and put the password into the Kubernetes Secret,"
                                + " not the password itself"));
        assertThat(connections.open()).isEmpty();
    }

    @Test
    @Order(2)
    void addedConnectionsCarryMessagesAtOnce() {
        ConfigService.Applied applied = config.apply(config(TestInfrastructure.RABBITMQ,
                "${OMB_RABBITMQ_FIRST_PASSWORD}"), ConfigFormat.YAML, "test", "partner on the first broker");
        assertThat(applied.changes()).containsExactly("added: reload");

        first.publishToRabbit("omb.nc.reload.in", "via first broker");
        assertThat(second.receiveFromMq("DEV.OMB.NC.RELOAD", 1, 15_000)).containsExactly("via first broker");
        assertThat(connections.open()).containsOnlyKeys("rabbitmq:partner", "ibmmq:central");
    }

    @Test
    @Order(3)
    void aChangedConnectionMovesTheRouteToTheNewBrokerAndClosesTheOldOne() {
        ConfigService.Applied applied = config.apply(config(SecondBrokers.RABBITMQ_2,
                "${OMB_RABBITMQ_SECOND_PASSWORD}"), ConfigFormat.YAML, "test", "partner moved to the second broker");
        assertThat(applied.changes()).containsExactly("changed: reload");

        second.publishToRabbit("omb.nc.reload.in", "via second broker");
        assertThat(second.receiveFromMq("DEV.OMB.NC.RELOAD", 1, 15_000)).containsExactly("via second broker");
        // The route no longer reads from the first broker.
        first.publishToRabbit("omb.nc.reload.in", "left on first broker");
        assertThat(second.receiveFromMq("DEV.OMB.NC.RELOAD", 1, 3_000)).isEmpty();
        assertThat(first.receiveFromRabbit("omb.nc.reload.in", 1, 3_000)).containsExactly("left on first broker");

        assertThat(connections.open()).containsOnlyKeys("rabbitmq:partner", "ibmmq:central");
        assertThat(rabbitComponents()).isEqualTo(1);
    }

    @Test
    @Order(4)
    void connectionsWithoutRoutesAreClosed() {
        String withoutRoute = config(SecondBrokers.RABBITMQ_2, "${OMB_RABBITMQ_SECOND_PASSWORD}")
                .replaceAll("(?s)  routes:.*", "  routes: []\n");
        ConfigService.Applied applied = config.apply(withoutRoute, ConfigFormat.YAML, "test", "route removed");
        assertThat(applied.changes()).containsExactly("removed: reload");
        assertThat(connections.open()).isEmpty();
        assertThat(rabbitComponents()).isZero();
        assertThat(camel.getComponentNames()).noneMatch(n -> n.startsWith("ibmmq-central-"));
        assertThat(config.versions()).hasSize(4);
        assertThat(List.of(config.export(ConfigFormat.YAML))).singleElement().asString()
                .contains("partner:", "${OMB_RABBITMQ_SECOND_PASSWORD}");
    }
}
