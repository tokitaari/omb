package io.github.tokitaari.omb.configstore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.flash;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import io.github.tokitaari.omb.support.BrokerClient;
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
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * The configuration editor in the web UI (database mode). Forms change the draft. Validation shows
 * errors and the diff. The connection test finds missing queues. Apply stores a version. You can
 * look at and restore versions. See docs/testing/test-catalog.md (T-65 to T-70, T-84, T-94, T-402).
 */
@SpringBootTest(properties = {
        "omb.config.source=database",
        "omb.config.seed-file=classpath:config/editor-seed.yml"
})
@AutoConfigureMockMvc
@DirtiesContext
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ConfigEditorIT {

    private static final String SEED = """
            omb:
              routes:
                - id: ed-one
                  source:
                    type: rabbitmq
                    queue: omb.ed.in
                  target:
                    type: rabbitmq
                    queue: omb.ed.out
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
    }

    @BeforeAll
    static void prepare() throws Exception {
        brokers = new BrokerClient();
        for (String queue : new String[] {"omb.ed.in", "omb.ed.out", "omb.ed.two.in", "omb.ed.two.out"}) {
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
        for (String queue : new String[] {"omb.ed.in", "omb.ed.out", "omb.ed.two.in", "omb.ed.two.out"}) {
            brokers.deleteRabbitQueue(queue);
        }
        brokers.close();
    }

    private static RequestPostProcessor admin() {
        return user("ada").roles("ADMIN");
    }

    private String html(MockHttpServletRequestBuilder request) throws Exception {
        return mvc.perform(request.with(admin()).with(csrf())).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private static MockHttpServletRequestBuilder draft(String path, String draft) {
        return post(path).header("HX-Request", "true").param("draft", draft).param("format", "yaml");
    }

    private static MockHttpServletRequestBuilder secondRoute(MockHttpServletRequestBuilder request) {
        return request.param("originalId", "")
                .param("route.id", "ed-two")
                .param("route.source.type", "rabbitmq").param("route.source.queue", "omb.ed.two.in")
                .param("route.target.type", "rabbitmq").param("route.target.queue", "omb.ed.two.out")
                .param("route.dead-letter.type", "")
                .param("route.filter", "");
    }

    @Test
    @Order(1)
    void adminsSeeTheEditorWithTheActiveVersion() throws Exception {
        String page = html(get("/config"));
        assertThat(page).contains("Database", "version 1", "id: ed-one", "Apply", "ed-one",
                "/api/config?format=json");
        assertThat(html(get("/"))).contains("href=\"/config\"");

        mvc.perform(get("/config").with(user("olga").roles("OPERATOR"))).andExpect(status().isForbidden());
        assertThat(mvc.perform(get("/").with(user("olga").roles("OPERATOR"))).andReturn().getResponse()
                .getContentAsString()).doesNotContain("href=\"/config\"");
    }

    /** T-402 */
    @Test
    @Order(2)
    void sftpConnectionsAndEndpointsCanBeEditedWithTheForms() throws Exception {
        assertThat(html(get("/config"))).contains("SFTP connections", "No SFTP connections.", "Add SFTP connection");
        String key = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl";

        String missing = html(draft("/config/draft/sftp", SEED).param("originalId", "")
                .param("sftp.name", "partner").param("sftp.host", "sftp.example").param("sftp.username", "omb")
                .param("sftp.password", "${OMB_SFTP_PARTNER_PASSWORD}").param("sftp.host-key", ""));
        assertThat(missing).contains("requires a host-key", "value=\"sftp.example\"");

        String added = html(draft("/config/draft/sftp", SEED).param("originalId", "")
                .param("sftp.name", "partner").param("sftp.host", "sftp.example").param("sftp.username", "omb")
                .param("sftp.private-key", "/keys/id").param("sftp.host-key", key));
        assertThat(added).contains("sftp.example:22", "SHA256:+DiY3wvvV6TuJJhbpZisF/zLDA0zPMSvHdkr4UvCOqU");
        String draft = org.springframework.web.util.HtmlUtils.htmlUnescape(added.substring(
                added.indexOf("spellcheck=\"false\">") + 19, added.indexOf("</textarea>")));

        assertThat(html(draft("/config/draft/sftp-form", draft).param("name", "partner")))
                .contains("SFTP connection partner", "value=\"/keys/id\"", key + "</textarea>");
        assertThat(html(draft("/config/draft/route-form", draft)))
                .contains("<option value=\"sftp\">sftp</option>", "<option value=\"partner\">partner</option>");
        String route = html(draft("/config/draft/route", draft).param("originalId", "")
                .param("route.id", "ed-sftp")
                .param("route.source.type", "sftp").param("route.source.connection", "partner")
                .param("route.source.directory", "out").param("route.source.stable-for", "5s")
                .param("route.target.type", "rabbitmq").param("route.target.queue", "omb.ed.out")
                .param("route.target.directory", "ignored")
                .param("route.dead-letter.type", ""));
        assertThat(route).contains("sftp:partner:out", "stable-for: 5s").doesNotContain("ignored");
        assertThat(html(draft("/config/draft/sftp/remove", draft).param("name", "partner")))
                .contains("No SFTP connections.");
    }

    @Test
    @Order(2)
    void serviceBusConnectionsAndEndpointsCanBeEditedWithTheForms() throws Exception {
        String page = html(get("/config"));
        assertThat(page).contains("Service Bus connections", "No Service Bus connections.", "Add Service Bus connection");

        String connection = html(draft("/config/draft/servicebus", SEED).param("originalId", "")
                .param("servicebus.name", "azure").param("servicebus.namespace", "contoso.servicebus.windows.net")
                .param("servicebus.connection-string", ""));
        assertThat(connection).contains("namespace: contoso.servicebus.windows.net", "Entra ID, contoso.servicebus.windows.net");
        String draft = connection.substring(connection.indexOf("spellcheck=\"false\">") + 19, connection.indexOf("</textarea>"))
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&");

        String form = html(draft("/config/draft/route-form", draft));
        assertThat(form).contains("<option value=\"servicebus\">servicebus</option>", "name=\"route.source.topic\"",
                "name=\"route.source.subscription\"", "name=\"route.source.sessions\"", "<option value=\"azure\">azure</option>");

        String added = html(draft("/config/draft/route", draft).param("originalId", "")
                .param("route.id", "ed-sb")
                .param("route.source.type", "servicebus").param("route.source.connection", "azure")
                .param("route.source.topic", "events").param("route.source.subscription", "omb")
                .param("route.source.sessions", "true")
                .param("route.target.type", "rabbitmq").param("route.target.queue", "omb.ed.sb")
                .param("route.dead-letter.type", ""));
        assertThat(added).contains("id: ed-sb", "type: servicebus", "topic: events", "subscription: omb", "sessions: true");

        String connectionForm = html(draft("/config/draft/servicebus-form", draft).param("name", "azure"));
        assertThat(connectionForm).contains("name=\"servicebus.namespace\"", "value=\"contoso.servicebus.windows.net\"");
    }

    @Test
    @Order(2)
    void theRouteFormChangesTheDraftOnly() throws Exception {
        String form = html(draft("/config/draft/route-form", SEED).param("id", "ed-one"));
        assertThat(form).contains("name=\"route.source.queue\"", "value=\"omb.ed.in\"");

        String added = html(secondRoute(draft("/config/draft/route", SEED)));
        assertThat(added).contains("id: ed-two", "queue: omb.ed.two.in");

        String invalid = html(draft("/config/draft/route", SEED).param("originalId", "")
                .param("route.id", "ed-bad").param("route.source.type", "rabbitmq")
                .param("route.target.type", "rabbitmq").param("route.target.queue", "x"));
        assertThat(invalid).contains("class=\"errors\"").doesNotContain("id: ed-bad");

        String removed = html(draft("/config/draft/route/remove", SEED).param("id", "ed-one"));
        assertThat(removed).contains("routes: []");

        assertThat(jdbc.queryForObject("SELECT count(*) FROM OMB_CONFIG_VERSION", Integer.class)).isEqualTo(1);
        assertThat(camel.getRoute("ed-two")).isNull();
    }

    @Test
    @Order(2)
    void namedRabbitMqAndIbmMqConnectionsCanBeEditedWithTheForms() throws Exception {
        String page = html(get("/config"));
        assertThat(page).contains("RabbitMQ connections", "IBM MQ connections", "Add RabbitMQ connection",
                "Add IBM MQ connection", "from the deployment settings");

        String rabbit = html(draft("/config/draft/rabbitmq", SEED).param("originalId", "")
                .param("rabbitmq.name", "partner").param("rabbitmq.host", "rmq.partner.local")
                .param("rabbitmq.port", "").param("rabbitmq.virtual-host", "orders")
                .param("rabbitmq.username", "omb").param("rabbitmq.password", "plain-secret"));
        assertThat(rabbit).contains("partner:", "host: rmq.partner.local", "virtual-host: orders",
                "<code>rmq.partner.local:5672/orders</code>");
        String draft = textOf(rabbit);

        String mq = html(draft("/config/draft/ibmmq", draft).param("originalId", "")
                .param("ibmmq.name", "central").param("ibmmq.queue-manager", "QM2")
                .param("ibmmq.channel", "DEV.APP.SVRCONN").param("ibmmq.conn-name", "mq2(1414)")
                .param("ibmmq.user", "app").param("ibmmq.password", "${OMB_IBMMQ_CENTRAL_PASSWORD}"));
        assertThat(mq).contains("central:", "queue-manager: QM2", "<code>QM2 at mq2(1414)</code>");
        draft = textOf(mq);

        String form = html(draft("/config/draft/route-form", draft));
        assertThat(form).contains("<option value=\"partner\">partner</option>",
                "<option value=\"central\">central</option>", "<option value=\"\">default</option>");

        String added = html(draft("/config/draft/route", draft).param("originalId", "")
                .param("route.id", "ed-named")
                .param("route.source.type", "ibmmq").param("route.source.connection", "central")
                .param("route.source.queue", "IN")
                .param("route.target.type", "rabbitmq").param("route.target.connection", "partner")
                .param("route.target.queue", "out")
                .param("route.dead-letter.type", ""));
        assertThat(added).contains("id: ed-named", "connection: central", "connection: partner",
                "<code>ibmmq:central:IN</code>", "<code>rabbitmq:partner:out</code>");

        String connectionForm = html(draft("/config/draft/rabbitmq-form", draft).param("name", "partner"));
        assertThat(connectionForm).contains("name=\"rabbitmq.host\"", "value=\"rmq.partner.local\"");

        // The plain password is refused when validating.
        String validation = html(post("/config/validate").header("HX-Request", "true")
                .param("draft", textOf(added)).param("format", "yaml"));
        assertThat(validation).contains("omb.rabbitmq.connections.partner.password: write a reference such as"
                + " ${OMB_RABBITMQ_PARTNER_PASSWORD}");

        String removed = html(draft("/config/draft/ibmmq/remove", draft).param("name", "central"));
        assertThat(textOf(removed)).doesNotContain("central");
    }

    @Test
    @Order(2)
    void tlsOfRabbitMqAndIbmMqConnectionsCanBeEditedWithTheForms() throws Exception {
        String page = html(get("/config"));
        assertThat(page).contains("<th>TLS</th>");

        String newForm = html(draft("/config/draft/rabbitmq-form", SEED));
        assertThat(newForm).contains("name=\"rabbitmq.tls\"", "<option value=\"off\" selected=\"selected\">off</option>",
                "name=\"rabbitmq.tls.ca\"", "name=\"rabbitmq.tls.keystore\"")
                .containsPattern("name=\"rabbitmq.tls.verify-hostname\" value=\"true\"\\s+checked=\"checked\"")
                .doesNotContain("rabbitmq.tls.cipher-suite");

        // Mutual TLS without host name verification (the checkbox is not sent).
        String rabbit = html(draft("/config/draft/rabbitmq", SEED).param("originalId", "")
                .param("rabbitmq.name", "secure").param("rabbitmq.host", "rmq.partner.local")
                .param("rabbitmq.port", "5671").param("rabbitmq.username", "omb")
                .param("rabbitmq.password", "${OMB_RABBITMQ_SECURE_PASSWORD}")
                .param("rabbitmq.tls", "on").param("rabbitmq.tls.ca", "/etc/omb/tls/partner/ca.crt")
                .param("rabbitmq.tls.truststore", "").param("rabbitmq.tls.truststore-password", "")
                .param("rabbitmq.tls.certificate", "/etc/omb/tls/partner/tls.crt")
                .param("rabbitmq.tls.private-key", "/etc/omb/tls/partner/tls.key")
                .param("rabbitmq.tls.private-key-password", "").param("rabbitmq.tls.keystore", "")
                .param("rabbitmq.tls.keystore-password", ""));
        String draft = textOf(rabbit);
        assertThat(draft).contains("tls:", "ca: /etc/omb/tls/partner/ca.crt", "verify-hostname: false");
        assertThat(rabbit).contains("<td>mutual TLS, no host name check</td>");

        String form = html(draft("/config/draft/rabbitmq-form", draft).param("name", "secure"));
        assertThat(form).contains("<option value=\"on\" selected=\"selected\">on</option>",
                "value=\"/etc/omb/tls/partner/tls.key\"")
                .doesNotContainPattern("name=\"rabbitmq.tls.verify-hostname\" value=\"true\"\\s+checked");

        // IBM MQ needs the cipher suite; the form says so and keeps what was typed.
        String refused = html(draft("/config/draft/ibmmq", draft).param("originalId", "")
                .param("ibmmq.name", "central").param("ibmmq.queue-manager", "QM2")
                .param("ibmmq.channel", "DEV.APP.SVRCONN").param("ibmmq.conn-name", "mq2(1414)")
                .param("ibmmq.user", "app").param("ibmmq.password", "${OMB_IBMMQ_CENTRAL_PASSWORD}")
                .param("ibmmq.tls", "on").param("ibmmq.tls.ca", "/etc/omb/tls/mq/ca.crt")
                .param("ibmmq.tls.verify-hostname", "true").param("ibmmq.tls.cipher-suite", ""));
        assertThat(refused).contains("requires tls.cipher-suite", "name=\"ibmmq.tls.cipher-suite\"",
                "value=\"/etc/omb/tls/mq/ca.crt\"");
        String mq = html(draft("/config/draft/ibmmq", draft).param("originalId", "")
                .param("ibmmq.name", "central").param("ibmmq.queue-manager", "QM2")
                .param("ibmmq.channel", "DEV.APP.SVRCONN").param("ibmmq.conn-name", "mq2(1414)")
                .param("ibmmq.user", "app").param("ibmmq.password", "${OMB_IBMMQ_CENTRAL_PASSWORD}")
                .param("ibmmq.tls", "on").param("ibmmq.tls.ca", "/etc/omb/tls/mq/ca.crt")
                .param("ibmmq.tls.verify-hostname", "true").param("ibmmq.tls.cipher-suite", "TLS_AES_256_GCM_SHA384")
                .param("ibmmq.tls.peer-name", "CN=qm2"));
        assertThat(textOf(mq)).contains("cipher-suite: TLS_AES_256_GCM_SHA384", "peer-name: CN=qm2");
        assertThat(mq).contains("<td>TLS</td>");

        // Switched off but kept.
        String kept = html(draft("/config/draft/rabbitmq", textOf(mq)).param("originalId", "secure")
                .param("rabbitmq.name", "secure").param("rabbitmq.host", "rmq.partner.local")
                .param("rabbitmq.username", "omb").param("rabbitmq.password", "${OMB_RABBITMQ_SECURE_PASSWORD}")
                .param("rabbitmq.tls", "kept").param("rabbitmq.tls.ca", "/etc/omb/tls/partner/ca.crt")
                .param("rabbitmq.tls.verify-hostname", "true"));
        assertThat(textOf(kept)).contains("enabled: false");
        assertThat(kept).contains("<td>off (settings kept)</td>");
    }

    private static String textOf(String html) {
        return html.substring(html.indexOf("spellcheck=\"false\">") + 19, html.indexOf("</textarea>"))
                .replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">")
                .replace("&amp;", "&");
    }

    @Test
    @Order(3)
    void validationShowsErrorsOrTheDiff() throws Exception {
        String typo = html(draft("/config/validate", SEED.replace("target:", "taget:")));
        assertThat(typo).contains("omb.routes[0].taget");

        String changed = html(draft("/config/validate", SEED.replace("omb.ed.out", "omb.ed.two.out")));
        assertThat(changed).contains("changed: ed-one", "class=\"del\"", "class=\"add\"", "queue: omb.ed.two.out");

        String json = html(post("/config/draft/format").header("HX-Request", "true").param("draft", SEED)
                .param("format", "yaml").param("to", "json"));
        assertThat(json).contains("&quot;routes&quot;");
    }

    @Test
    @Order(4)
    void theConnectionTestFindsMissingQueues() throws Exception {
        String result = html(draft("/config/test", SEED.replace("omb.ed.out", "omb.ed.missing")));
        assertThat(result).contains("omb.ed.in", "omb.ed.missing", "not found");
        // T-161: the connection test reaches into other systems, so it is audited.
        assertThat(jdbc.queryForList("SELECT detail FROM OMB_AUDIT_LOG WHERE username = 'ada'"
                + " AND action = 'config.test' AND outcome = 'failed'", String.class))
                .anySatisfy(d -> assertThat(d).matches("\\d+ checks?, \\d+ failed: .*omb\\.ed\\.missing.*"));
    }

    @Test
    @Order(5)
    void applyingStoresAVersionAndStartsTheRoute() throws Exception {
        String withTwo = SEED + """
                    - id: ed-two
                      source: {type: rabbitmq, queue: omb.ed.two.in}
                      target: {type: rabbitmq, queue: omb.ed.two.out}
                """;
        mvc.perform(post("/config/apply").with(admin()).with(csrf()).param("draft", withTwo)
                        .param("format", "yaml").param("comment", "second route"))
                .andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/config"))
                .andExpect(flash().attribute("message", "Version 2 is active: added: ed-two"));
        assertThat(camel.getRoute("ed-two")).isNotNull();
        brokers.publishToRabbit("omb.ed.two.in", "via editor");
        assertThat(brokers.receiveFromRabbit("omb.ed.two.out", 1, 10_000)).containsExactly("via editor");

        String refused = html(post("/config/apply").param("draft", withTwo.replace("target:", "taget:"))
                .param("format", "yaml").param("comment", ""));
        assertThat(refused).contains("omb.routes[0].taget", "taget:");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM OMB_CONFIG_VERSION", Integer.class)).isEqualTo(2);
    }

    @Test
    @Order(6)
    void versionsCanBeViewedAndRestored() throws Exception {
        String page = html(get("/config"));
        assertThat(page).contains("second route", "/config/versions/2");

        String version = html(get("/config/versions/2"));
        // The active version cannot be restored; earlier ones can.
        assertThat(version).contains("Version 2", "second route", "+    - id: ed-two").doesNotContain(">Restore<");
        assertThat(html(get("/config/versions/1"))).contains("Version 1", "First version.", ">Restore<");

        mvc.perform(post("/config/versions/1/restore").with(admin()).with(csrf()))
                .andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/config"))
                .andExpect(flash().attribute("message", "Version 3 is active: removed: ed-two"));
        assertThat(camel.getRoute("ed-two")).isNull();
    }
}
