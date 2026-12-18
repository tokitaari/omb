package io.github.tokitaari.omb.configstore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.apache.camel.CamelContext;
import org.apache.camel.Route;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * Database mode: the configuration comes from a seed file. The tests edit it through the API and
 * validate it. The bridge applies it without restart and builds only the changed routes again. It
 * stores versions, rolls back when a route cannot start, and restores an earlier version.
 * See docs/testing/test-catalog.md (T-53 to T-59).
 */
@SpringBootTest(properties = {
        "omb.config.source=database",
        "omb.config.seed-file=classpath:config/reload-seed.yml",
        "OMB_SMB_TEST_PASSWORD=" + TestInfrastructure.SMB_PASSWORD
})
@AutoConfigureMockMvc
@DirtiesContext
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ConfigReloadIT {

    private static final String[] QUEUES = {"omb.cr.keep.in", "omb.cr.keep.out", "omb.cr.change.in",
            "omb.cr.change.out1", "omb.cr.change.out2", "omb.cr.remove.in", "omb.cr.remove.out", "omb.cr.remove.dlq",
            "omb.cr.added.in", "omb.cr.added.out"};

    private static final String EDITED = """
            omb:
              routes:
                - id: keep
                  source: {type: rabbitmq, queue: omb.cr.keep.in}
                  target: {type: rabbitmq, queue: omb.cr.keep.out}
                - id: change
                  source: {type: rabbitmq, queue: omb.cr.change.in}
                  target: {type: rabbitmq, queue: omb.cr.change.out2}
                - id: added
                  source: {type: rabbitmq, queue: omb.cr.added.in}
                  target: {type: rabbitmq, queue: omb.cr.added.out}
            """;

    private static BrokerClient brokers;

    @Autowired
    MockMvc mvc;

    @Autowired
    CamelContext camel;

    @Autowired
    JdbcTemplate jdbc;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
        registry.add("omb.ui.users[0].username", () -> "root");
        registry.add("omb.ui.users[0].password", () -> "{bcrypt}" + new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder().encode("root-pass"));
        registry.add("omb.ui.users[0].roles", () -> "admin");
    }

    @BeforeAll
    static void prepare() throws Exception {
        brokers = new BrokerClient();
        for (String queue : QUEUES) {
            brokers.declareRabbitQueue(queue);
        }
        try (var db = java.sql.DriverManager.getConnection(TestInfrastructure.POSTGRES.getJdbcUrl(),
                TestInfrastructure.POSTGRES.getUsername(), TestInfrastructure.POSTGRES.getPassword());
                var sql = db.createStatement()) {
            sql.execute("DO $$ BEGIN IF to_regclass('omb_config_version') IS NOT NULL THEN "
                    + "TRUNCATE OMB_CONFIG_VERSION RESTART IDENTITY; END IF; END $$");
        }
    }

    @AfterAll
    static void cleanUp() {
        for (String queue : QUEUES) {
            brokers.deleteRabbitQueue(queue);
        }
        brokers.close();
    }

    private static RequestPostProcessor admin() {
        return user("ada").roles("ADMIN");
    }

    private int versions() {
        return jdbc.queryForObject("SELECT count(*) FROM OMB_CONFIG_VERSION", Integer.class);
    }

    @Test
    @Order(1)
    void firstStartSeedsVersion1FromTheFile() throws Exception {
        String yaml = mvc.perform(get("/api/config").with(admin())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(yaml).startsWith("omb:\n").contains("id: keep", "id: change", "id: remove");

        String versions = mvc.perform(get("/api/config/versions").with(admin())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<Integer>read(versions, "$[0].version")).isEqualTo(1);
        assertThat(JsonPath.<String>read(versions, "$[0].createdBy")).isEqualTo("system");
        assertThat(JsonPath.<Boolean>read(versions, "$[0].active")).isTrue();
        assertThat(mvc.perform(get("/api/config/mode").with(admin())).andReturn().getResponse()
                .getContentAsString()).contains("database");

        brokers.publishToRabbit("omb.cr.change.in", "before");
        assertThat(brokers.receiveFromRabbit("omb.cr.change.out1", 1, 10_000)).containsExactly("before");
    }

    @Test
    @Order(2)
    void invalidOrUnsafeConfigurationIsRejectedAndNothingChanges() throws Exception {
        String typo = mvc.perform(put("/api/config").with(admin()).with(csrf()).contentType("application/yaml")
                        .content(EDITED.replace("target: {type: rabbitmq, queue: omb.cr.added.out}",
                                "taget: {type: rabbitmq, queue: omb.cr.added.out}")))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<java.util.List<String>>read(typo, "$.errors")).anySatisfy(e ->
                assertThat(e).contains("omb.routes[2].taget"));

        String plain = mvc.perform(post("/api/config/validate").with(admin()).with(csrf())
                        .contentType("application/yaml")
                        .content(EDITED + "  smb:\n    nas: {host: nas, share: s, username: u, password: secret}\n"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<Boolean>read(plain, "$.valid")).isFalse();
        assertThat(JsonPath.<java.util.List<String>>read(plain, "$.errors")).anySatisfy(e ->
                assertThat(e).contains("omb.smb.nas.password"));

        // T-147: an expression that reads a secret of the pod is refused.
        String secret = mvc.perform(put("/api/config").with(admin()).with(csrf()).contentType("application/yaml")
                        .content(EDITED.replace("target: {type: rabbitmq, queue: omb.cr.added.out}",
                                "target: {type: rabbitmq, queue: omb.cr.added.out}\n      transform: \"${env:OMB_DB_PASSWORD}\"")))
                .andExpect(status().isBadRequest()).andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<java.util.List<String>>read(secret, "$.errors")).anySatisfy(e ->
                assertThat(e).startsWith("omb.routes[2].transform: ${env:OMB_DB_PASSWORD} is not allowed."));

        assertThat(versions()).isEqualTo(1);
        assertThat(camel.getRoute("remove")).isNotNull();
    }

    @Test
    @Order(3)
    void validationShowsTheDifferenceToTheActiveVersion() throws Exception {
        String result = mvc.perform(post("/api/config/validate").with(admin()).with(csrf())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(new io.github.tokitaari.omb.config.ConfigCodec().write(
                                new io.github.tokitaari.omb.config.ConfigCodec().read(EDITED,
                                        io.github.tokitaari.omb.config.ConfigFormat.YAML).config(),
                                io.github.tokitaari.omb.config.ConfigFormat.JSON)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<Boolean>read(result, "$.valid")).isTrue();
        assertThat(JsonPath.<String>read(result, "$.diff"))
                .contains("-        queue: omb.cr.change.out1", "+        queue: omb.cr.change.out2", "-    - id: remove",
                        "+    - id: added");
        assertThat(JsonPath.<java.util.List<String>>read(result, "$.changes"))
                .containsExactlyInAnyOrder("added: added", "changed: change", "removed: remove");
        assertThat(versions()).isEqualTo(1);
    }

    @Test
    @Order(4)
    void applyingRebuildsOnlyChangedRoutesWithoutRestart() throws Exception {
        Route keepBefore = camel.getRoute("keep");

        String result = mvc.perform(put("/api/config").param("comment", "move change to out2")
                        .with(admin()).with(csrf()).contentType("application/yaml").content(EDITED))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<Integer>read(result, "$.version")).isEqualTo(2);
        assertThat(camel.getRoute("keep")).isSameAs(keepBefore);
        assertThat(camel.getRoute("remove")).isNull();
        assertThat(camel.getRoute("remove-dead-letter")).isNull();
        assertThat(camel.getRoute("remove-resend")).isNull();

        brokers.publishToRabbit("omb.cr.change.in", "after");
        brokers.publishToRabbit("omb.cr.added.in", "new route");
        brokers.publishToRabbit("omb.cr.remove.in", "nobody listens");
        brokers.publishToRabbit("omb.cr.keep.in", "still here");
        assertThat(brokers.receiveFromRabbit("omb.cr.change.out2", 1, 10_000)).containsExactly("after");
        assertThat(brokers.receiveFromRabbit("omb.cr.added.out", 1, 10_000)).containsExactly("new route");
        assertThat(brokers.receiveFromRabbit("omb.cr.keep.out", 1, 10_000)).containsExactly("still here");
        assertThat(brokers.receiveFromRabbit("omb.cr.change.out1", 1, 1_000)).isEmpty();
        assertThat(brokers.receiveFromRabbit("omb.cr.remove.out", 1, 1_000)).isEmpty();

        assertThat(jdbc.queryForObject("SELECT comment FROM OMB_CONFIG_VERSION WHERE version = 2", String.class))
                .isEqualTo("move change to out2");
        assertThat(jdbc.queryForList("SELECT action FROM OMB_AUDIT_LOG WHERE username = 'ada' ORDER BY id DESC",
                String.class)).first().isEqualTo("config.apply");
    }

    @Test
    @Order(5)
    void aRouteThatCannotStartRollsBackTheWholeChange() throws Exception {
        // The filter is not a valid Simple expression, so the changed route cannot start.
        String broken = EDITED.replace("target: {type: rabbitmq, queue: omb.cr.change.out2}",
                "target: {type: rabbitmq, queue: omb.cr.change.out3}\n      filter: \"${header.foo\"");

        String result = mvc.perform(put("/api/config").with(admin()).with(csrf())
                        .contentType("application/yaml").content(broken))
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<String>read(result, "$.error")).contains("route 'change'");
        assertThat(versions()).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT outcome FROM OMB_AUDIT_LOG WHERE username = 'ada' ORDER BY id DESC",
                String.class)).first().isEqualTo("failed");
        brokers.publishToRabbit("omb.cr.change.in", "rolled back");
        assertThat(brokers.receiveFromRabbit("omb.cr.change.out2", 1, 10_000)).containsExactly("rolled back");
    }

    @Test
    @Order(6)
    void anEarlierVersionCanBeRestored() throws Exception {
        String result = mvc.perform(post("/api/config/versions/1/restore").with(admin()).with(csrf()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();

        assertThat(JsonPath.<Integer>read(result, "$.version")).isEqualTo(3);
        assertThat(camel.getRoute("remove")).isNotNull();
        assertThat(camel.getRoute("added")).isNull();
        assertThat(jdbc.queryForObject("SELECT content FROM OMB_CONFIG_VERSION WHERE version = 3", String.class))
                .isEqualTo(jdbc.queryForObject("SELECT content FROM OMB_CONFIG_VERSION WHERE version = 1", String.class));
        assertThat(jdbc.queryForObject("SELECT comment FROM OMB_CONFIG_VERSION WHERE version = 3", String.class))
                .isEqualTo("restore of version 1");
        brokers.publishToRabbit("omb.cr.change.in", "restored");
        assertThat(brokers.receiveFromRabbit("omb.cr.change.out1", 1, 10_000)).containsExactly("restored");
    }

    @Test
    @Order(7)
    void onlyAdminsMayUseTheConfigurationApiAndScriptsUseBasicAuth() throws Exception {
        mvc.perform(get("/api/config").with(user("olga").roles("OPERATOR"))).andExpect(status().isForbidden());
        mvc.perform(get("/api/config")).andExpect(status().isUnauthorized());
        // Session-based requests need a CSRF token; scripts with HTTP Basic do not.
        mvc.perform(post("/api/config/validate").with(admin()).contentType("application/yaml").content(EDITED))
                .andExpect(status().isForbidden());
        mvc.perform(post("/api/config/validate").with(httpBasic("root", "root-pass"))
                        .contentType("application/yaml").content(EDITED))
                .andExpect(status().isOk());
        mvc.perform(get("/api/config").param("format", "json").with(httpBasic("root", "root-pass")))
                .andExpect(status().isOk());
        mvc.perform(get("/api/config/schema").with(httpBasic("root", "root-pass"))).andExpect(status().isOk());
        mvc.perform(get("/api/config").with(httpBasic("root", "wrong"))).andExpect(status().isUnauthorized());

        // Every script request authenticates; only failed attempts go to the audit log, not each success.
        assertThat(jdbc.queryForList("SELECT outcome FROM OMB_AUDIT_LOG WHERE username = 'root' AND action = 'login'",
                String.class)).containsExactly("failed");
    }
}
