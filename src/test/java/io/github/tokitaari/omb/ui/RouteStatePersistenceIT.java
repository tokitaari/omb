package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.apache.camel.CamelContext;
import org.apache.camel.ServiceStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * A route an operator stopped stays stopped after a restart and consumes nothing until it is
 * started again. See docs/testing/test-catalog.md (T-47).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=rsp",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.rsp.in",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.rsp.out"
})
@DirtiesContext
class RouteStatePersistenceIT {

    private static BrokerClient brokers;

    @Autowired
    CamelContext camel;

    @Autowired
    RouteControl routeControl;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() throws Exception {
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.rsp.in");
        brokers.declareRabbitQueue("omb.rsp.out");
        // State left behind by an earlier run of the bridge: the operator had stopped the route.
        try (Connection db = DriverManager.getConnection(TestInfrastructure.POSTGRES.getJdbcUrl(),
                TestInfrastructure.POSTGRES.getUsername(), TestInfrastructure.POSTGRES.getPassword());
                Statement sql = db.createStatement()) {
            sql.execute("CREATE TABLE IF NOT EXISTS OMB_ROUTE_STATE (route_id VARCHAR(100) PRIMARY KEY, "
                    + "stopped BOOLEAN NOT NULL, changed_at TIMESTAMP WITH TIME ZONE NOT NULL, changed_by VARCHAR(255))");
            sql.execute("DELETE FROM OMB_ROUTE_STATE WHERE route_id = 'rsp'");
            sql.execute("INSERT INTO OMB_ROUTE_STATE VALUES ('rsp', TRUE, now(), 'olga')");
        }
        brokers.publishToRabbit("omb.rsp.in", "waiting");
    }

    @AfterAll
    static void cleanUp() {
        brokers.deleteRabbitQueue("omb.rsp.in");
        brokers.deleteRabbitQueue("omb.rsp.out");
        brokers.close();
    }

    @Test
    void stoppedRouteStaysStoppedAfterRestartUntilStarted() throws Exception {
        assertThat(camel.getRouteController().getRouteStatus("rsp")).isEqualTo(ServiceStatus.Stopped);
        assertThat(brokers.receiveFromRabbit("omb.rsp.out", 1, 3_000)).isEmpty();

        routeControl.start("rsp", "olga");

        assertThat(camel.getRouteController().getRouteStatus("rsp")).isEqualTo(ServiceStatus.Started);
        assertThat(brokers.receiveFromRabbit("omb.rsp.out", 1, 10_000)).containsExactly("waiting");
    }
}
