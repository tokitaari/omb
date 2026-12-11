package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.Map;

import com.jayway.jsonpath.JsonPath;
import io.github.tokitaari.omb.OmbApplication;
import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.web.client.RestClient;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationContext;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * A bridge with only SMB shares: the default RabbitMQ and IBM MQ connections are switched off, so
 * no broker is needed and the pod becomes ready. See docs/testing/test-catalog.md (T-136, T-137).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "management.endpoint.health.show-details=always",
        "omb.rabbitmq.enabled=false",
        "omb.ibmmq.enabled=false",
        // Nothing listens here: the bridge must not try to connect.
        "spring.rabbitmq.host=127.0.0.1",
        "spring.rabbitmq.port=1",
        "omb.ibmmq.conn-name=127.0.0.1(1)",
        "omb.routes[0].id=smb-only",
        "omb.routes[0].source.type=smb",
        "omb.routes[0].source.connection=test",
        "omb.routes[0].source.directory=smbonly-in",
        "omb.routes[0].target.type=smb",
        "omb.routes[0].target.connection=test",
        "omb.routes[0].target.directory=smbonly-out"
})
@AutoConfigureMockMvc
@DirtiesContext
class SmbOnlyIT {

    private static BrokerClient smb;

    @Autowired
    MockMvc mvc;

    @Autowired
    ApplicationContext context;

    @LocalManagementPort
    int managementPort;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.registerDatabaseAndSmb(registry);
    }

    @BeforeAll
    static void prepare() {
        smb = new BrokerClient();
    }

    @AfterAll
    static void cleanUp() {
        smb.close();
    }

    /** T-136 */
    @Test
    void anSmbOnlyBridgeIsReadyAndMovesFilesWithoutBrokers() throws Exception {
        String readiness = RestClient.create("http://localhost:" + managementPort)
                .get().uri("/actuator/health/readiness").retrieve().body(String.class);
        assertThat(JsonPath.<String>read(readiness, "$.status")).isEqualTo("UP");
        Map<String, Object> components = JsonPath.read(readiness, "$.components");
        assertThat(components).containsKey("db").doesNotContainKeys("rabbit", "jms");
        assertThat(context.containsBean("ibmMqConnectionFactory")).isFalse();

        smb.writeSmbFile("smbonly-in", "order-1.xml", "<order id='1'/>");
        Awaitility.await().atMost(Duration.ofSeconds(20))
                .until(() -> smb.listSmbFiles("smbonly-out").contains("order-1.xml"));
        assertThat(smb.readSmbFile("smbonly-out", "order-1.xml")).isEqualTo("<order id='1'/>");

        String editor = mvc.perform(get("/config").with(user("ada").roles("ADMIN")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(editor).contains("switched off (omb.rabbitmq.enabled=false)",
                "switched off (omb.ibmmq.enabled=false)");
    }

    /** T-137 */
    @Test
    void aRouteOnASwitchedOffDefaultConnectionStopsTheStart() {
        // Command-line arguments, because default properties would lose against application.yml.
        String[] args = {
                "--server.port=0",
                "--spring.datasource.url=" + TestInfrastructure.POSTGRES.getJdbcUrl(),
                "--spring.datasource.username=" + TestInfrastructure.POSTGRES.getUsername(),
                "--spring.datasource.password=" + TestInfrastructure.POSTGRES.getPassword(),
                "--omb.rabbitmq.enabled=false",
                "--omb.ibmmq.enabled=false",
                "--omb.routes[0].id=needs-rabbit",
                "--omb.routes[0].source.type=rabbitmq",
                "--omb.routes[0].source.queue=in",
                "--omb.routes[0].target.type=ibmmq",
                "--omb.routes[0].target.queue=OUT"};
        SpringApplicationBuilder app = new SpringApplicationBuilder(OmbApplication.class);
        assertThatThrownBy(() -> app.run(args)).rootCause().hasMessageContaining(
                "omb.routes[0].source: uses the default RabbitMQ connection, which is switched off"
                        + " (omb.rabbitmq.enabled=false)")
                .hasMessageContaining("omb.routes[0].target: uses the default IBM MQ connection");
    }
}
