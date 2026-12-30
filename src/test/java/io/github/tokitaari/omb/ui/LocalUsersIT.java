package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestBuilders.formLogin;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.security.test.web.servlet.response.SecurityMockMvcResultMatchers.authenticated;
import static org.springframework.security.test.web.servlet.response.SecurityMockMvcResultMatchers.unauthenticated;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.List;
import java.util.Map;

import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

/**
 * Local users that an admin manages in the web UI, next to the users of the configuration. See
 * docs/testing/test-catalog.md (T-340 to T-342).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=users-route",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.users.in",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.users.out"
})
@AutoConfigureMockMvc
@DirtiesContext
class LocalUsersIT {

    private static final String PASSWORD = "a long password";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
        registry.add("omb.ui.users[0].username", () -> "ops");
        registry.add("omb.ui.users[0].password", () -> "{bcrypt}" + new BCryptPasswordEncoder(4).encode("ops-pass"));
        registry.add("omb.ui.users[0].roles", () -> "admin");
    }

    @BeforeEach
    void noUsers() {
        jdbc.update("DELETE FROM OMB_USER");
    }

    /** T-340 */
    @Test
    void anAddedUserLogsInWithTheRoleAndOnlyAHashIsStored() throws Exception {
        assertThat(change("create", "username", " Anna.B ", "password", PASSWORD, "role", "OPERATOR")).containsEntry("message", "User Anna.B added.");

        // Capital and small letters are not different.
        mvc.perform(formLogin().user("anna.b").password(PASSWORD)).andExpect(authenticated().withUsername("Anna.B").withRoles("OPERATOR"));
        mvc.perform(formLogin().user("Anna.B").password("wrong")).andExpect(unauthenticated());
        mvc.perform(get("/audit").with(httpBasic("Anna.B", PASSWORD))).andExpect(status().isForbidden());
        assertThat(jdbc.queryForObject("SELECT password FROM OMB_USER", String.class)).startsWith("{bcrypt}");
        assertThat(jdbc.queryForList("SELECT concat(username, target, detail) FROM OMB_AUDIT_LOG", String.class))
                .contains("opsAnna.Brole operator").noneMatch(entry -> entry.contains(PASSWORD));
        assertThat(page("/users")).contains("Anna.B", "Web UI", "ops", "Installation", "read-only").doesNotContain("{bcrypt}");
    }

    /** T-340 */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            OPS     | a long password | The configuration already has a user
            ANNA    | a long password | already exists
            a b     | a long password | maximum of 64 letters
            <b>     | a long password | maximum of 64 letters
            ''      | a long password | maximum of 64 letters
            eva     | short           | minimum of 12 characters
            eva-long-name | Eva-Long-Name | different from the user name
            """)
    void wrongUsersAreRefused(String username, String password, String error) throws Exception {
        create("anna", "VIEWER");
        assertThat((String) change("create", "username", username, "password", password, "role", "VIEWER").get("error")).contains(error);
        assertThat(jdbc.queryForList("SELECT username FROM OMB_USER", String.class)).containsExactly("anna");
    }

    /** T-340 */
    @Test
    void aPasswordThatBcryptCannotReadCompletelyIsRefused() throws Exception {
        assertThat(change("create", "username", "eva", "password", "ü".repeat(37), "role", "VIEWER").get("error"))
                .isEqualTo("The password must have a maximum of 72 bytes.");
        assertThat(change("create", "username", "eva", "password", "ü".repeat(36), "role", "VIEWER")).containsKey("message");
        mvc.perform(formLogin().user("eva").password("ü".repeat(36))).andExpect(authenticated());
    }

    /** T-341 */
    @Test
    void eachChangeEndsTheOpenSessionsImmediately() throws Exception {
        List<String[]> changes = List.of(
                new String[] {"role", "username", "anna", "role", "ADMIN"},
                new String[] {"password", "username", "anna", "password", "another password"},
                new String[] {"block", "username", "anna", "blocked", "true"},
                new String[] {"delete", "username", "anna"});
        for (String[] change : changes) {
            noUsers();
            create("anna", "VIEWER");
            create("eva", "VIEWER");
            MockHttpSession anna = logIn("anna");
            MockHttpSession background = logIn("anna");
            MockHttpSession eva = logIn("eva");
            mvc.perform(get("/").session(anna)).andExpect(status().isOk());

            assertThat(change(change[0], java.util.Arrays.copyOfRange(change, 1, change.length))).as(change[0]).containsKey("message");

            mvc.perform(get("/").session(anna)).andExpect(redirectedUrl("/login?changed"));
            assertThat(anna.isInvalid()).isTrue();
            mvc.perform(get("/fragments/overview").session(background).header("HX-Request", "true")).andExpect(status().isUnauthorized());
            mvc.perform(get("/").session(eva)).andExpect(status().isOk());
        }
    }

    /** T-341 */
    @Test
    void aNewUserWithTheNameOfADeletedUserDoesNotGetItsSession() throws Exception {
        create("anna", "VIEWER");
        MockHttpSession old = logIn("anna");
        change("delete", "username", "anna");
        create("anna", "ADMIN");
        mvc.perform(get("/audit").session(old)).andExpect(redirectedUrl("/login?changed"));
    }

    /** T-341 */
    @Test
    void roleBlockAndPasswordWorkForTheNextLogin() throws Exception {
        create("anna", "VIEWER");
        change("role", "username", "anna", "role", "ADMIN");
        mvc.perform(formLogin().user("anna").password(PASSWORD)).andExpect(authenticated().withRoles("ADMIN"));
        change("block", "username", "anna", "blocked", "true");
        mvc.perform(formLogin().user("anna").password(PASSWORD)).andExpect(unauthenticated());
        mvc.perform(get("/").with(httpBasic("anna", PASSWORD))).andExpect(status().isUnauthorized());
        assertThat(page("/users")).contains("blocked");
        change("block", "username", "anna", "blocked", "false");
        change("password", "username", "anna", "password", "another password");
        mvc.perform(formLogin().user("anna").password(PASSWORD)).andExpect(unauthenticated());
        mvc.perform(formLogin().user("anna").password("another password")).andExpect(authenticated());
    }

    /** T-341 */
    @Test
    void usersOfTheConfigurationAndTheOwnUserStay() throws Exception {
        for (String action : new String[] {"role", "password", "block", "delete"}) {
            assertThat(change(action, "username", "ops", "role", "VIEWER", "password", PASSWORD, "blocked", "true").get("error"))
                    .as(action).isEqualTo("The web UI has no user with the name ops.");
        }
        mvc.perform(get("/users/edit").param("username", "ops").with(user("ops").roles("ADMIN"))).andExpect(status().isNotFound());
        mvc.perform(formLogin().user("ops").password("ops-pass")).andExpect(authenticated().withRoles("ADMIN"));

        create("anna", "ADMIN");
        MockHttpSession anna = logIn("anna");
        for (String action : new String[] {"role", "block", "delete"}) {
            var result = mvc.perform(post("/users/" + action).param("username", "Anna").param("role", "VIEWER").param("blocked", "true")
                    .session(anna).with(csrf())).andReturn();
            assertThat((String) result.getFlashMap().get("error")).as(action).startsWith("You cannot change your own role");
        }
        mvc.perform(get("/users").session(anna)).andExpect(status().isOk());
    }

    /** T-341 */
    @Test
    void aUserOfTheConfigurationWinsOverAUserWithTheSameName() throws Exception {
        create("anna", "VIEWER");
        jdbc.update("UPDATE OMB_USER SET username = 'OPS'");
        mvc.perform(formLogin().user("ops").password("ops-pass")).andExpect(authenticated().withRoles("ADMIN"));
        mvc.perform(formLogin().user("ops").password(PASSWORD)).andExpect(unauthenticated());
        assertThat(page("/users")).contains("not in use");
        assertThat(change("delete", "username", "OPS")).containsKey("message");
    }

    /** T-341 */
    @Test
    void aChangeWithoutAnAuditEntryDoesNotStay() throws Exception {
        create("anna", "VIEWER");
        jdbc.execute("ALTER TABLE OMB_AUDIT_LOG ADD CONSTRAINT no_success CHECK (outcome <> 'ok') NOT VALID");
        try {
            assertThat((String) change("role", "username", "anna", "role", "ADMIN").get("error")).startsWith("The change of the user failed");
            assertThat((String) change("create", "username", "eva", "password", PASSWORD, "role", "ADMIN").get("error"))
                    .startsWith("The change of the user failed");
        } finally {
            jdbc.execute("ALTER TABLE OMB_AUDIT_LOG DROP CONSTRAINT no_success");
        }
        assertThat(jdbc.queryForList("SELECT username || ' ' || role FROM OMB_USER", String.class)).containsExactly("anna VIEWER");
    }

    /** T-343 */
    @Test
    void aTestWithTooManyGroupsGivesNoResultForTheRole() throws Exception {
        String groups = java.util.stream.IntStream.range(0, 500).mapToObj(i -> "g" + i + "\n").collect(java.util.stream.Collectors.joining());
        assertThat(((UsersController.TestResult) change("test-groups", "groups", groups + "omb-admin").get("groupTest")).text())
                .isEqualTo("Enter a maximum of 500 groups. The test did not examine them.");
        assertThat(((UsersController.TestResult) change("test-groups", "groups", groups).get("groupTest")).text())
                .startsWith("These groups give no role.");
    }

    /** T-341 */
    @Test
    void onlyAdminsManageUsers() throws Exception {
        for (MockHttpServletRequestBuilder request : List.of(get("/users"), get("/users/edit").param("username", "anna"),
                post("/users/create").with(csrf()), post("/users/test").with(csrf()))) {
            mvc.perform(request.with(user("olga").roles("OPERATOR"))).andExpect(status().isForbidden());
        }
        assertThat(mvc.perform(get("/").with(user("olga").roles("OPERATOR"))).andReturn().getResponse().getContentAsString())
                .doesNotContain("href=\"/users\"");
        mvc.perform(post("/users/create").param("username", "eva").param("password", PASSWORD).param("role", "ADMIN")
                .with(user("ops").roles("ADMIN"))).andExpect(status().isForbidden()); // no CSRF token
    }

    /** T-342 */
    @Test
    void theTestOfALocalUserTellsTheResultWithoutALogin() throws Exception {
        create("anna", "OPERATOR");
        assertThat(test("Anna", PASSWORD)).isEqualTo("The login of anna works. The role is operator.");
        assertThat(test("ops", "ops-pass")).isEqualTo("The login of ops works. The role is admin.");
        assertThat(test("anna", "")).isEqualTo("The user anna exists and has the role operator. The password was not tested.");
        assertThat(test("nobody", "x")).isEqualTo("No local user has the name nobody.");
        change("block", "username", "anna", "blocked", "true");
        assertThat(test("anna", PASSWORD)).isEqualTo("The user anna is blocked and cannot log in.");
        change("block", "username", "anna", "blocked", "false");
        for (int i = 0; i < 5; i++) {
            assertThat(test("anna", "wrong")).isEqualTo("The password of anna is wrong.");
        }
        assertThat(test("anna", PASSWORD)).startsWith("Too many failed tests of this user.");
        // The failed tests do not lock the login.
        mvc.perform(formLogin().user("anna").password(PASSWORD)).andExpect(authenticated());
        assertThat(page("/users")).contains("is not configured");
        assertThat(jdbc.queryForList("SELECT outcome FROM OMB_AUDIT_LOG WHERE action = 'user.test' AND target = 'nobody'", String.class))
                .containsExactly("failed");
    }

    private void create(String username, String role) throws Exception {
        assertThat(change("create", "username", username, "password", PASSWORD, "role", role)).containsKey("message");
    }

    private String test(String username, String password) throws Exception {
        return ((UsersController.TestResult) change("test", "username", username, "password", password).get("localTest")).text();
    }

    /** Sends a form of the page as the admin "ops" and gives the message for the next page. */
    private Map<String, Object> change(String action, String... parameters) throws Exception {
        MockHttpServletRequestBuilder request = post("/users/" + action).with(user("ops").roles("ADMIN")).with(csrf());
        for (int i = 0; i < parameters.length; i += 2) {
            request.param(parameters[i], parameters[i + 1]);
        }
        return mvc.perform(request).andExpect(status().is3xxRedirection()).andReturn().getFlashMap();
    }

    private String page(String path) throws Exception {
        return mvc.perform(get(path).with(user("ops").roles("ADMIN"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
    }

    private MockHttpSession logIn(String username) throws Exception {
        return (MockHttpSession) mvc.perform(formLogin().user(username).password(PASSWORD)).andExpect(authenticated())
                .andReturn().getRequest().getSession();
    }
}
