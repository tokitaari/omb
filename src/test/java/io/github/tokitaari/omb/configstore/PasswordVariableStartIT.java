package io.github.tokitaari.omb.configstore;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.DriverManager;
import java.util.HashMap;
import java.util.Map;

import io.github.tokitaari.omb.OmbApplication;
import io.github.tokitaari.omb.config.ActiveConfiguration;
import io.github.tokitaari.omb.config.ConfigFormat;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * Database mode starts again after an admin added connections in the web UI, with the recommended
 * names of the password variables in the environment. See docs/testing/test-catalog.md (T-421).
 */
class PasswordVariableStartIT {

    private static final Map<String, Object> VARIABLES = Map.of(
            "OMB_SMB_NAS_PASSWORD", "nas-secret",
            "OMB_RABBITMQ_CONNECTIONS_EU_PASSWORD", "eu-secret",
            "OMB_IBMMQ_CONNECTIONS_CENTRAL_PASSWORD", "mq-secret");

    private static final String CONFIG = """
            omb:
              smb:
                nas: {host: nas.local, share: s, username: u, password: "${OMB_SMB_NAS_PASSWORD}"}
              rabbitmq:
                connections:
                  eu: {host: eu.local, username: u, password: "${OMB_RABBITMQ_CONNECTIONS_EU_PASSWORD}"}
              ibmmq:
                connections:
                  central: {queue-manager: QM2, channel: C, conn-name: mq2(1414), user: u,
                            password: "${OMB_IBMMQ_CONNECTIONS_CENTRAL_PASSWORD}"}
            """;

    @Test
    void theBridgeStartsAgainWithConnectionsFromTheWebUi() throws Exception {
        clearStoredConfiguration();
        try (var first = start()) {
            first.getBean(ConfigService.class).apply(CONFIG, ConfigFormat.YAML, "test", "three connections");
        }
        try (var second = start()) {
            var config = second.getBean(ActiveConfiguration.class).get();
            assertThat(config.smb().get("nas").password()).isEqualTo("nas-secret");
            assertThat(config.rabbitmq().connections().get("eu").password()).isEqualTo("eu-secret");
            assertThat(config.ibmmq().connections().get("central").password()).isEqualTo("mq-secret");
        } finally {
            clearStoredConfiguration();
        }
    }

    private static ConfigurableApplicationContext start() {
        Map<String, Object> properties = new HashMap<>();
        TestInfrastructure.register((name, value) -> properties.put(name, value.get()));
        // Without the test share, the stored connections are the only ones.
        properties.keySet().removeIf(name -> name.startsWith("omb.smb."));
        properties.put("omb.config.source", "database");
        properties.put("server.port", "0");
        properties.put("management.server.port", "0");
        String[] args = properties.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue())
                .toArray(String[]::new);
        StandardEnvironment environment = new StandardEnvironment();
        Map<String, Object> variables = new HashMap<>(environment.getSystemEnvironment());
        variables.putAll(VARIABLES);
        // Spring reads variables as settings only from the source with this name.
        environment.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                new SystemEnvironmentPropertySource(
                        StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables));
        return new SpringApplicationBuilder(OmbApplication.class).environment(environment).run(args);
    }

    private static void clearStoredConfiguration() throws Exception {
        try (var db = DriverManager.getConnection(TestInfrastructure.POSTGRES.getJdbcUrl(),
                TestInfrastructure.POSTGRES.getUsername(), TestInfrastructure.POSTGRES.getPassword());
                var sql = db.createStatement()) {
            sql.execute("DO $$ BEGIN IF to_regclass('omb_config_version') IS NOT NULL THEN "
                    + "TRUNCATE OMB_CONFIG_VERSION RESTART IDENTITY; END IF; END $$");
        }
    }
}
