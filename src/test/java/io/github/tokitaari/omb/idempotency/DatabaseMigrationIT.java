package io.github.tokitaari.omb.idempotency;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Map;

import io.github.tokitaari.omb.support.TestInfrastructure;
import io.github.tokitaari.omb.ui.ExternalLogins;
import io.github.tokitaari.omb.ui.LocalUsers;
import io.github.tokitaari.omb.ui.Role;
import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.config.YamlPropertiesFactoryBean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;

/**
 * The database tables come from versioned Flyway migrations. A new database gets them. A database
 * that the earlier schema.sql created becomes version 1. With a separate migration user, the own
 * user of the bridge cannot change the audit log. See docs/testing/test-catalog.md (T-168, T-369).
 */
class DatabaseMigrationIT {

    private static Map<Object, Object> flywaySettings;

    @BeforeAll
    static void settings() {
        TestInfrastructure.POSTGRES.isRunning();
        YamlPropertiesFactoryBean yaml = new YamlPropertiesFactoryBean();
        yaml.setResources(new ClassPathResource("application.yml"));
        flywaySettings = yaml.getObject();
    }

    private static String url(String database) {
        return TestInfrastructure.POSTGRES.getJdbcUrl().replaceAll("/[^/?]+(\\?|$)", "/" + database + "$1");
    }

    private static void admin(String sql) throws Exception {
        try (Connection c = DriverManager.getConnection(TestInfrastructure.POSTGRES.getJdbcUrl(),
                TestInfrastructure.POSTGRES.getUsername(), TestInfrastructure.POSTGRES.getPassword());
                Statement s = c.createStatement()) {
            s.execute(sql);
        }
    }

    /** Flyway as application.yml configures it. */
    private static Flyway flyway(String database, String user, String password, String appUser) {
        return Flyway.configure()
                .dataSource(url(database), user, password)
                .locations(String.valueOf(flywaySettings.get("spring.flyway.locations")))
                .baselineOnMigrate(Boolean.parseBoolean(String.valueOf(flywaySettings.get("spring.flyway.baseline-on-migrate"))))
                .baselineVersion(String.valueOf(flywaySettings.get("spring.flyway.baseline-version")))
                .placeholders(Map.of("appUser", appUser))
                .load();
    }

    private static JdbcTemplate jdbc(String database, String user, String password) throws Exception {
        return new JdbcTemplate(new SingleConnectionDataSource(DriverManager.getConnection(url(database), user,
                password), true));
    }

    /** T-340: in Turkish, the small letter of I is not i. The bridge must find the user also there. */
    @Test
    void userNamesDoNotDependOnTheLanguageOfTheDatabase() throws Exception {
        admin("CREATE DATABASE omb_turkish TEMPLATE template0 LOCALE_PROVIDER icu ICU_LOCALE 'tr'");
        String user = TestInfrastructure.POSTGRES.getUsername();
        String password = TestInfrastructure.POSTGRES.getPassword();
        flyway("omb_turkish", user, password, user).migrate();
        LocalUsers users = new LocalUsers(java.util.List.of(), jdbc("omb_turkish", user, password),
                PasswordEncoderFactories.createDelegatingPasswordEncoder());
        users.create("Ipek", "a long password", Role.VIEWER, "ada");
        assertThat(users.stored("ipek")).isPresent();
        assertThatThrownBy(() -> users.create("ipek", "a long password", Role.ADMIN, "ada")).hasMessageContaining("already exists");
        users.changeRole("IPEK", Role.OPERATOR, "ada");
        users.delete("ipek");
        assertThat(users.stored("Ipek")).isEmpty();
    }

    @Test
    void aNewDatabaseGetsAllTables() throws Exception {
        admin("CREATE DATABASE omb_new");
        String user = TestInfrastructure.POSTGRES.getUsername();
        String password = TestInfrastructure.POSTGRES.getPassword();
        MigrateResult result = flyway("omb_new", user, password, user).migrate();

        assertThat(result.migrationsExecuted).isGreaterThanOrEqualTo(1);
        assertThat(jdbc("omb_new", user, password).queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'", String.class))
                .contains("camel_messageprocessed", "omb_route_state", "omb_audit_log", "omb_config_version",
                        "omb_message_event", "omb_user", "omb_external_login", "flyway_schema_history");
    }

    @Test
    void aDatabaseOfTheEarlierSchemaSqlIsTakenOver() throws Exception {
        admin("CREATE DATABASE omb_old");
        String user = TestInfrastructure.POSTGRES.getUsername();
        String password = TestInfrastructure.POSTGRES.getPassword();
        JdbcTemplate old = jdbc("omb_old", user, password);
        old.execute(Files.readString(Path.of("src/test/resources/db/schema-before-flyway.sql")));
        old.update("INSERT INTO OMB_AUDIT_LOG (at, username, action, outcome) VALUES (now(), 'ada', 'login', 'ok')");

        flyway("omb_old", user, password, user).migrate();

        assertThat(old.queryForObject("SELECT COUNT(*) FROM OMB_AUDIT_LOG", Integer.class)).isEqualTo(1);
        assertThat(old.queryForList("SELECT version || ' ' || type FROM flyway_schema_history ORDER BY installed_rank",
                String.class)).containsExactly("0 BASELINE", "1 SQL", "2 SQL", "3 SQL");
    }

    @Test
    void aDatabaseWithOnlySomeTablesGetsTheMissingOnes() throws Exception {
        admin("CREATE DATABASE omb_partial");
        String user = TestInfrastructure.POSTGRES.getUsername();
        String password = TestInfrastructure.POSTGRES.getPassword();
        JdbcTemplate partial = jdbc("omb_partial", user, password);
        partial.execute("CREATE TABLE CAMEL_MESSAGEPROCESSED (processorName VARCHAR(255), messageId VARCHAR(100), "
                + "createdAt TIMESTAMP)");

        flyway("omb_partial", user, password, user).migrate();

        assertThat(partial.queryForList(
                "SELECT table_name FROM information_schema.tables WHERE table_schema = 'public'", String.class))
                .contains("omb_route_state", "omb_audit_log", "omb_config_version");
    }

    @Test
    void withAMigrationUserTheBridgeUserCannotChangeTheAuditLog() throws Exception {
        admin("CREATE DATABASE omb_split");
        admin("CREATE USER omb_owner PASSWORD 'owner-pass'");
        admin("CREATE USER omb_app PASSWORD 'app-pass'");
        admin("GRANT ALL ON DATABASE omb_split TO omb_owner");
        admin("ALTER DATABASE omb_split OWNER TO omb_owner");

        flyway("omb_split", "omb_owner", "owner-pass", "omb_app").migrate();

        JdbcTemplate app = jdbc("omb_split", "omb_app", "app-pass");
        app.update("INSERT INTO OMB_AUDIT_LOG (at, username, action, outcome) VALUES (now(), 'ada', 'login', 'ok')");
        assertThat(app.queryForObject("SELECT COUNT(*) FROM OMB_AUDIT_LOG", Integer.class)).isEqualTo(1);
        app.update("INSERT INTO OMB_ROUTE_STATE (route_id, stopped, changed_at) VALUES ('r', true, now())");
        app.update("UPDATE OMB_ROUTE_STATE SET stopped = false WHERE route_id = 'r'");
        app.update("INSERT INTO CAMEL_MESSAGEPROCESSED (processorName, messageId, createdAt) VALUES ('r', 'm', now())");
        app.update("DELETE FROM CAMEL_MESSAGEPROCESSED WHERE processorName = 'r'");
        app.update("INSERT INTO OMB_CONFIG_VERSION (created_at, created_by, content, active) VALUES (now(), 'a', 'x', false)");
        app.update("UPDATE OMB_CONFIG_VERSION SET active = true");
        LocalUsers users = new LocalUsers(java.util.List.of(), app, PasswordEncoderFactories.createDelegatingPasswordEncoder());
        users.create("anna", "a long password", Role.VIEWER, "ada");
        users.block("anna", true, "ada");
        users.delete("anna");
        ExternalLogins logins = new ExternalLogins(app);
        logins.record("sso", "1", "kate", java.util.List.of("a"), false);
        logins.record("sso", "1", "kate", java.util.List.of("a", "x\nomb-admin", ""), false);
        // One group with a line break stays one group.
        assertThat(logins.recent(10)).singleElement()
                .satisfies(login -> assertThat(login.groups()).containsExactly("a", "x\nomb-admin", ""));
        logins.remove("sso", "1");
        assertThat(logins.recent(10)).isEmpty();

        // T-369 The bridge deletes old rows of the message history, but it cannot change a row.
        app.update("INSERT INTO OMB_MESSAGE_EVENT (at, processing_id, route_id, event) VALUES (now(), 'p', 'r', 'received')");
        assertThatThrownBy(() -> app.update("UPDATE OMB_MESSAGE_EVENT SET event = 'delivered'"))
                .rootCause().hasMessageContaining("permission denied");
        app.update("DELETE FROM OMB_MESSAGE_EVENT");

        assertThatThrownBy(() -> app.update("DELETE FROM OMB_AUDIT_LOG")).rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> app.update("UPDATE OMB_AUDIT_LOG SET username = 'eve'"))
                .rootCause().hasMessageContaining("permission denied");
        assertThatThrownBy(() -> app.execute("DROP TABLE OMB_ROUTE_STATE")).rootCause().hasMessageContaining("must be owner");
    }
}
