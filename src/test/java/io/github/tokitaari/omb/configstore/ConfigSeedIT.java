package io.github.tokitaari.omb.configstore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.DriverManager;
import java.sql.ResultSet;
import java.util.HashMap;
import java.util.Map;

import io.github.tokitaari.omb.OmbApplication;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.Test;
import org.springframework.boot.builder.SpringApplicationBuilder;

/**
 * Database mode refuses an unsafe seed file before storing anything, so a later start does not
 * find a stored version it cannot run. See docs/testing/test-catalog.md (T-62).
 */
class ConfigSeedIT {

    @Test
    void anUnsafeSeedStopsTheStartAndIsNotStored() throws Exception {
        try (var db = connection(); var sql = db.createStatement()) {
            sql.execute("DO $$ BEGIN IF to_regclass('omb_config_version') IS NOT NULL THEN "
                    + "TRUNCATE OMB_CONFIG_VERSION RESTART IDENTITY; END IF; END $$");
        }
        Map<String, Object> properties = new HashMap<>();
        TestInfrastructure.register((name, value) -> properties.put(name, value.get()));
        properties.put("omb.config.source", "database");
        properties.put("omb.config.seed-file", "classpath:config/unsafe-seed.yml");

        // As command-line arguments, which take precedence over application.yml (default properties do not).
        String[] args = properties.entrySet().stream().map(e -> "--" + e.getKey() + "=" + e.getValue())
                .toArray(String[]::new);
        assertThatThrownBy(() -> new SpringApplicationBuilder(OmbApplication.class).run(args))
                .rootCause()
                .hasMessageContaining("the seed file classpath:config/unsafe-seed.yml")
                .hasMessageContaining("omb.smb.nas.password");

        try (var db = connection(); var sql = db.createStatement();
                ResultSet rs = sql.executeQuery("SELECT count(*) FROM OMB_CONFIG_VERSION")) {
            rs.next();
            assertThat(rs.getInt(1)).isZero();
        }
    }

    private static java.sql.Connection connection() throws Exception {
        return DriverManager.getConnection(TestInfrastructure.POSTGRES.getJdbcUrl(),
                TestInfrastructure.POSTGRES.getUsername(), TestInfrastructure.POSTGRES.getPassword());
    }
}
