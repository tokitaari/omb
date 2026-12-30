package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

import java.time.Duration;
import java.util.List;

import com.jayway.jsonpath.DocumentContext;
import com.jayway.jsonpath.JsonPath;
import io.github.tokitaari.omb.config.ActiveConfiguration;
import io.github.tokitaari.omb.config.IbmMqConnection;
import io.github.tokitaari.omb.config.IbmMqConnections;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.configstore.ConnectionTester;
import io.github.tokitaari.omb.deadletter.DeadLetter;
import io.github.tokitaari.omb.deadletter.DeadLetterService;
import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.SecondBrokers;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.client.RestClient;

/**
 * Routes between two RabbitMQ brokers and two IBM MQ queue managers. They use the default
 * connections from the deployment settings, and the named connections {@code partner} (second
 * RabbitMQ broker) and {@code central} (queue manager QM2). Messages go to the broker that the
 * endpoint names. The bridge parks and resends dead letters through the named connection. The
 * connection test uses the named connections, and readiness reports them.
 * See docs/testing/test-catalog.md (T-85).
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        // This test reads the health components; by default only admins see them (T-149).
        "management.endpoint.health.show-details=always",
        // Default IBM MQ (QM1) -> named RabbitMQ broker 'partner'.
        "omb.routes[0].id=qm1-to-partner",
        "omb.routes[0].source.type=ibmmq",
        "omb.routes[0].source.queue=DEV.OMB.NC.IN",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.connection=partner",
        "omb.routes[0].target.queue=nc.out",
        // Named RabbitMQ broker 'partner' -> named IBM MQ queue manager 'central' (QM2).
        "omb.routes[1].id=partner-to-central",
        "omb.routes[1].source.type=rabbitmq",
        "omb.routes[1].source.connection=partner",
        "omb.routes[1].source.queue=nc.in",
        "omb.routes[1].target.type=ibmmq",
        "omb.routes[1].target.connection=central",
        "omb.routes[1].target.queue=DEV.OMB.NC.OUT",
        // QM2 -> partner queue that is missing at first; dead letters go to a queue on QM2.
        "omb.routes[2].id=central-poison",
        "omb.routes[2].source.type=ibmmq",
        "omb.routes[2].source.connection=central",
        "omb.routes[2].source.queue=DEV.OMB.NC.POISON",
        "omb.routes[2].target.type=rabbitmq",
        "omb.routes[2].target.connection=partner",
        "omb.routes[2].target.queue=nc.late",
        "omb.routes[2].redelivery.max-redeliveries=1",
        "omb.routes[2].redelivery.initial-delay=50ms",
        "omb.routes[2].dead-letter.type=ibmmq",
        "omb.routes[2].dead-letter.connection=central",
        "omb.routes[2].dead-letter.queue=DEV.OMB.NC.DLQ",
        "omb.ibmmq.connections.central.queue-manager=QM2",
        "omb.ibmmq.connections.central.channel=DEV.APP.SVRCONN",
        "omb.ibmmq.connections.central.user=app",
        "omb.ibmmq.connections.central.password=${OMB_IBMMQ_CENTRAL_PASSWORD}",
        "omb.rabbitmq.connections.partner.password=${OMB_RABBITMQ_PARTNER_PASSWORD}"
})
@DirtiesContext
class NamedConnectionsIT {

    private static BrokerClient first;
    private static BrokerClient second;

    @Autowired
    DeadLetterService deadLetters;

    @Autowired
    ConnectionTester tester;

    @Autowired
    ActiveConfiguration active;

    @Autowired
    MessagingConnections connections;

    @LocalManagementPort
    int managementPort;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
        registry.add("omb.ibmmq.connections.central.conn-name", SecondBrokers::qm2ConnName);
        registry.add("OMB_IBMMQ_CENTRAL_PASSWORD", () -> TestInfrastructure.MQ_APP_PASSWORD);
        registry.add("omb.rabbitmq.connections.partner.host", SecondBrokers.RABBITMQ_2::getHost);
        registry.add("omb.rabbitmq.connections.partner.port", SecondBrokers.RABBITMQ_2::getAmqpPort);
        registry.add("omb.rabbitmq.connections.partner.username", SecondBrokers.RABBITMQ_2::getAdminUsername);
        registry.add("OMB_RABBITMQ_PARTNER_PASSWORD", SecondBrokers.RABBITMQ_2::getAdminPassword);
    }

    @BeforeAll
    static void prepare() {
        first = new BrokerClient();
        second = SecondBrokers.client();
        first.drainMq("DEV.OMB.NC.IN");
        SecondBrokers.QM2_QUEUES.forEach(second::drainMq);
        second.declareRabbitQueue("nc.in");
        second.declareRabbitQueue("nc.out");
        second.deleteRabbitQueue("nc.late");
    }

    @AfterAll
    static void cleanUp() {
        for (String queue : List.of("nc.in", "nc.out", "nc.late")) {
            second.deleteRabbitQueue(queue);
        }
        first.close();
        second.close();
    }

    @Test
    void defaultQueueManagerToNamedRabbitMqBroker() {
        first.putToMq("DEV.OMB.NC.IN", "to partner");

        assertThat(second.receiveFromRabbit("nc.out", 1, 15_000)).containsExactly("to partner");
    }

    @Test
    void namedRabbitMqBrokerToNamedQueueManager() {
        second.publishToRabbit("nc.in", "to central");

        assertThat(second.receiveFromMq("DEV.OMB.NC.OUT", 1, 15_000)).containsExactly("to central");
    }

    @Test
    void deadLettersAreParkedAndResentThroughTheNamedConnections() {
        second.putToMq("DEV.OMB.NC.POISON", "parked on QM2");

        await().atMost(Duration.ofSeconds(20)).until(() -> deadLetters.list("central-poison", 10).size() == 1);
        DeadLetter parked = deadLetters.list("central-poison", 10).get(0);
        assertThat(parked.bodyText()).isEqualTo("parked on QM2");
        assertThat(parked.headers()).containsEntry("ombDeadLetterSource", "ibmmq:central:DEV.OMB.NC.POISON");

        second.declareRabbitQueue("nc.late");
        deadLetters.resend("central-poison", parked.id(), "test");

        assertThat(second.receiveFromRabbit("nc.late", 1, 15_000)).containsExactly("parked on QM2");
        assertThat(deadLetters.list("central-poison", 10)).isEmpty();
    }

    @Test
    void connectionTestUsesTheNamedConnectionsAndReportsWrongCredentials() {
        List<ConnectionTester.Check> checks = tester.test(active.get());
        // The target of central-poison exists only after the dead-letter test has created it.
        assertThat(checks).filteredOn(c -> !(c.route().equals("central-poison") && c.role().equals("target")))
                .hasSize(6).allSatisfy(check -> assertThat(check.ok()).as(check.toString()).isTrue());
        assertThat(checks).filteredOn(c -> c.route().equals("partner-to-central") && c.role().equals("target"))
                .singleElement().satisfies(c -> {
                    assertThat(c.endpoint()).isEqualTo("ibmmq:central:DEV.OMB.NC.OUT");
                    assertThat(c.detail()).isEqualTo("queue DEV.OMB.NC.OUT can be written");
                });
        // DEV.OMB.NC.OUT exists only on QM2, so this check passing proves the named connection was used.

        IbmMqConnection central = active.get().ibmmq().connections().get("central");
        OmbProperties wrongPassword = new OmbProperties(active.get().routes(), active.get().smb(),
                active.get().servicebus(), active.get().rabbitmq(), new IbmMqConnections(java.util.Map.of("central",
                new IbmMqConnection(central.queueManager(), central.channel(), central.connName(), central.user(),
                        "wrong"))));
        assertThat(tester.test(wrongPassword))
                .filteredOn(c -> c.endpoint().startsWith("ibmmq:central:"))
                .isNotEmpty()
                .allSatisfy(c -> {
                    assertThat(c.ok()).isFalse();
                    assertThat(c.detail()).contains("2035");
                });
        // Testing a draft opens no connection for the running routes.
        assertThat(connections.open()).containsOnlyKeys("rabbitmq:partner", "ibmmq:central");
    }

    @Test
    void readinessReportsTheNamedConnectionsThatRoutesUse() {
        String body = RestClient.create("http://localhost:" + managementPort)
                .get().uri("/actuator/health/readiness").retrieve().body(String.class);

        DocumentContext health = JsonPath.parse(body);
        assertThat(health.read("$.status", String.class)).isEqualTo("UP");
        assertThat(health.read("$.components.rabbitConnections.status", String.class)).isEqualTo("UP");
        assertThat(health.read("$.components.rabbitConnections.details.partner", String.class)).isEqualTo("UP");
        assertThat(health.read("$.components.ibmmqConnections.status", String.class)).isEqualTo("UP");
        assertThat(health.read("$.components.ibmmqConnections.details.central", String.class)).isEqualTo("UP");
    }
}
