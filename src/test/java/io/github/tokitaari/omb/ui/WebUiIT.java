package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.response.SecurityMockMvcResultMatchers.authenticated;
import static org.springframework.security.test.web.servlet.response.SecurityMockMvcResultMatchers.unauthenticated;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.time.Duration;
import java.util.List;

import io.github.tokitaari.omb.deadletter.DeadLetter;
import io.github.tokitaari.omb.deadletter.DeadLetterService;
import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.apache.camel.CamelContext;
import org.apache.camel.ServiceStatus;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.info.BuildProperties;
import org.springframework.boot.info.GitProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * Web UI: login, role checks, route overview, stopping and starting routes, handling dead letters
 * and the audit log. See docs/testing/test-catalog.md (T-39 to T-45, T-117).
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "omb.routes[0].id=ui-rabbit",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.ui.in",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.ui.out",
        "omb.routes[0].redelivery.max-redeliveries=1",
        "omb.routes[0].redelivery.initial-delay=50ms",
        "omb.routes[0].dead-letter.type=rabbitmq",
        "omb.routes[0].dead-letter.queue=omb.ui.dlq"
})
@AutoConfigureMockMvc
@DirtiesContext
class WebUiIT {

    private static BrokerClient brokers;

    @org.springframework.boot.test.web.server.LocalManagementPort
    int managementPort;

    @Autowired
    MockMvc mvc;

    @Autowired
    CamelContext camel;

    @Autowired
    DeadLetterService deadLetters;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    RouteOverview overview;

    @Autowired
    BuildProperties build;

    @Autowired
    GitProperties git;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
        // All entries of a list must come from the same property source.
        registry.add("omb.ui.users[0].username", () -> "vera");
        // Passwords are stored as hashes; {bcrypt} is the expected format.
        registry.add("omb.ui.users[0].password", () ->
                PasswordEncoderFactories.createDelegatingPasswordEncoder().encode("vera-pass"));
        registry.add("omb.ui.users[0].roles", () -> "viewer");
        registry.add("omb.ui.users[1].username", () -> "olga");
        registry.add("omb.ui.users[1].password", () -> "{bcrypt}" + new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder().encode("olga-pass"));
        registry.add("omb.ui.users[1].roles", () -> "operator");
    }

    @BeforeAll
    static void prepare() {
        brokers = new BrokerClient();
        brokers.declareRabbitQueue("omb.ui.in");
        brokers.declareRabbitQueue("omb.ui.dlq");
        brokers.deleteRabbitQueue("omb.ui.out");
    }

    @AfterAll
    static void cleanUp() {
        for (String queue : new String[] {"omb.ui.in", "omb.ui.dlq", "omb.ui.out"}) {
            brokers.deleteRabbitQueue(queue);
        }
        brokers.close();
    }

    @Test
    void anonymousUsersMustLogIn() throws Exception {
        // Probes and metrics are on the management port: HealthEndpointIT and ObservabilityIT.
        mvc.perform(get("/")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/login"));
        mvc.perform(get("/login")).andExpect(status().isOk())
                .andExpect(content().string(org.hamcrest.Matchers.containsString("name=\"username\"")));
    }

    // T-117 Without branding settings the UI keeps its name and gains a default favicon and a version footer
    // with the git commit of the build
    @Test
    void withoutBrandingTheUiKeepsItsNameAndShowsTheVersionInTheFooter() throws Exception {
        String login = mvc.perform(get("/login")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(login).contains("<title>Log in · Open Message Bridge</title>", "<html lang=\"en\">",
                        "<h1>Open Message Bridge</h1>", "<link rel=\"icon\" href=\"/favicon.svg\" type=\"image/svg+xml\">")
                .doesNotContain("class=\"logo\"", "class=\"env\"", "data-theme");
        String overview = mvc.perform(get("/").with(user("vera").roles("VIEWER"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(overview).contains("<a class=\"brand\" href=\"/\">Open Message Bridge</a>",
                        "<footer class=\"footer\">",
                        "Version " + build.getVersion() + " (" + git.getShortCommitId() + ")")
                .doesNotContain("Powered by");
        mvc.perform(get("/favicon.svg")).andExpect(status().isOk());
        mvc.perform(get("/branding/theme.css")).andExpect(status().isOk());
        assertThat(git.getShortCommitId()).matches("[0-9a-f]{7,}");
        // /actuator/info is on the management port (T-149).
        String info = org.springframework.web.client.RestClient.create("http://localhost:" + managementPort)
                .get().uri("/actuator/info").retrieve().body(String.class);
        assertThat(com.jayway.jsonpath.JsonPath.<String>read(info, "$.build.version")).isEqualTo(build.getVersion());
        assertThat(com.jayway.jsonpath.JsonPath.<String>read(info, "$.git.commit.id")).isEqualTo(git.getShortCommitId());
    }

    @Test
    void localUsersLogInWithHashedOrPlainPasswordsAndWrongPasswordsFail() throws Exception {
        mvc.perform(formLogin().user("vera").password("vera-pass")).andExpect(authenticated().withUsername("vera")
                .withRoles("VIEWER"));
        mvc.perform(formLogin().user("olga").password("olga-pass")).andExpect(authenticated().withRoles("OPERATOR"));
        mvc.perform(formLogin().user("vera").password("wrong")).andExpect(unauthenticated());
        mvc.perform(formLogin().user("nobody").password("vera-pass")).andExpect(unauthenticated());
    }

    @Test
    void viewerSeesRoutesAndConnectionsButCannotOperate() throws Exception {
        String page = mvc.perform(get("/").with(user("vera").roles("VIEWER")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(page).contains("ui-rabbit", "rabbitmq:omb.ui.in", "rabbitmq:omb.ui.out", "Started")
                .contains("rabbit", "jms", "db");

        mvc.perform(post("/routes/ui-rabbit/stop").with(csrf()).with(user("vera").roles("VIEWER")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/routes/ui-rabbit/dead-letters").with(user("vera").roles("VIEWER")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/audit").with(user("vera").roles("VIEWER"))).andExpect(status().isForbidden());
        assertThat(camel.getRouteController().getRouteStatus("ui-rabbit")).isEqualTo(ServiceStatus.Started);
    }

    @Test
    void operatorStopsAndStartsARouteThatStaysStoppedAcrossRestartsAndIsAudited() throws Exception {
        mvc.perform(post("/routes/ui-rabbit/stop").with(user("olga").roles("OPERATOR")))
                .andExpect(status().isForbidden()); // no CSRF token

        mvc.perform(post("/routes/ui-rabbit/stop").with(csrf()).with(user("olga").roles("OPERATOR")))
                .andExpect(status().is3xxRedirection());
        assertThat(camel.getRouteController().getRouteStatus("ui-rabbit")).isEqualTo(ServiceStatus.Stopped);
        assertThat(jdbc.queryForObject("SELECT stopped FROM OMB_ROUTE_STATE WHERE route_id = 'ui-rabbit'",
                Boolean.class)).isTrue();

        mvc.perform(post("/routes/ui-rabbit/start").with(csrf()).with(user("olga").roles("OPERATOR")))
                .andExpect(status().is3xxRedirection());
        assertThat(camel.getRouteController().getRouteStatus("ui-rabbit")).isEqualTo(ServiceStatus.Started);
        assertThat(jdbc.queryForObject("SELECT stopped FROM OMB_ROUTE_STATE WHERE route_id = 'ui-rabbit'",
                Boolean.class)).isFalse();

        assertThat(jdbc.queryForList("SELECT action FROM OMB_AUDIT_LOG WHERE username = 'olga' AND route_id = "
                + "'ui-rabbit' AND action IN ('route.stop', 'route.start') ORDER BY id", String.class))
                .containsExactly("route.stop", "route.start");
    }

    @Test
    void operatorReviewsResendsAndDeletesDeadLettersAndAdminSeesTheAuditLog() throws Exception {
        brokers.deleteRabbitQueue("omb.ui.out");
        deadLetters.list("ui-rabbit", 100).forEach(d -> deadLetters.delete("ui-rabbit", d.id(), "test"));
        RouteOverview.RouteView before = route();
        brokers.publishToRabbit("omb.ui.in", "keep me");
        brokers.publishToRabbit("omb.ui.in", "drop me");
        await().atMost(Duration.ofSeconds(20)).until(() -> deadLetters.list("ui-rabbit", 10).size() == 2);
        List<DeadLetter> parked = deadLetters.list("ui-rabbit", 10);
        // Dead letters are not counted as delivered.
        await().atMost(Duration.ofSeconds(5)).until(() -> route().deadLettered() == before.deadLettered() + 2);
        assertThat(route().succeeded()).isEqualTo(before.succeeded());

        String page = mvc.perform(get("/routes/ui-rabbit/dead-letters").with(user("olga").roles("OPERATOR")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(page).contains("keep me", "drop me", "unroutable", parked.get(0).id());

        brokers.declareRabbitQueue("omb.ui.out");
        mvc.perform(post("/routes/ui-rabbit/dead-letters/resend?id={id}", parked.get(0).id())
                        .with(csrf()).with(user("olga").roles("OPERATOR")))
                .andExpect(status().is3xxRedirection());
        mvc.perform(post("/routes/ui-rabbit/dead-letters/delete?id={id}", parked.get(1).id())
                        .with(csrf()).with(user("olga").roles("OPERATOR")))
                .andExpect(status().is3xxRedirection());

        assertThat(brokers.receiveFromRabbit("omb.ui.out", 2, 5_000)).containsExactly("keep me");
        assertThat(deadLetters.list("ui-rabbit", 10)).isEmpty();
        await().atMost(Duration.ofSeconds(5)).until(() -> route().succeeded() == before.succeeded() + 1);
        assertThat(route().deadLettered()).isEqualTo(before.deadLettered() + 2);

        String audit = mvc.perform(get("/audit").with(user("ada").roles("ADMIN")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(audit).contains("olga", "dead-letter.resend", "dead-letter.delete", parked.get(0).id(),
                parked.get(1).id());
        // T-155: reading message content is audited too.
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM OMB_AUDIT_LOG WHERE username = 'olga'"
                + " AND action = 'dead-letter.view' AND route_id = 'ui-rabbit' AND detail = '2 dead letters shown'",
                Integer.class)).isGreaterThanOrEqualTo(1);
    }

    private RouteOverview.RouteView route() {
        return overview.routes().stream().filter(r -> r.id().equals("ui-rabbit")).findFirst().orElseThrow();
    }

    @Test
    void htmlIsEscaped() throws Exception {
        brokers.deleteRabbitQueue("omb.ui.out");
        brokers.publishToRabbit("omb.ui.in", "<script>alert(1)</script>");
        await().atMost(Duration.ofSeconds(20)).until(() -> deadLetters.list("ui-rabbit", 10).stream()
                .anyMatch(d -> d.bodyText().startsWith("<script>")));

        String page = mvc.perform(get("/routes/ui-rabbit/dead-letters").with(user("olga").roles("OPERATOR")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(page).doesNotContain("<script>alert(1)</script>").contains("&lt;script&gt;");
        deadLetters.list("ui-rabbit", 10).forEach(d -> deadLetters.delete("ui-rabbit", d.id(), "test"));
    }
}
