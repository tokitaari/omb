package io.github.tokitaari.omb.configstore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.tokitaari.omb.config.ActiveConfiguration;
import io.github.tokitaari.omb.config.ConfigCodec;
import io.github.tokitaari.omb.config.ConfigFormat;
import io.github.tokitaari.omb.config.ConfigRules;
import io.github.tokitaari.omb.config.OmbProperties;
import org.junit.jupiter.api.Test;
import org.springframework.core.io.DefaultResourceLoader;
import org.springframework.mock.env.MockEnvironment;

/**
 * The bridge checks route expressions from configuration files at the start. Only file mode can
 * switch the check off. See docs/testing/test-catalog.md (T-148).
 */
class ExpressionPolicyStartTest {

    private static final OmbProperties UNSAFE = new ConfigCodec().read("""
            omb:
              routes:
                - id: leak
                  source: {type: rabbitmq, queue: a}
                  target: {type: rabbitmq, queue: b}
                  transform: "${sysenv.OMB_DB_PASSWORD}"
            """, ConfigFormat.YAML).config();

    private ActiveConfiguration start(ConfigSource source, boolean unrestricted) throws Exception {
        return new ConfigStoreConfiguration().activeConfiguration(
                new ConfigStoreProperties(source, null, unrestricted), UNSAFE, null, new ConfigCodec(),
                new ConfigRules(new MockEnvironment()), new DefaultResourceLoader());
    }

    @Test
    void fileModeRefusesToStartWithAnUnsafeExpression() {
        assertThatThrownBy(() -> start(ConfigSource.FILE, false))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageStartingWith("Cannot start with the route configuration: omb.routes[0].transform:"
                        + " ${sysenv.OMB_DB_PASSWORD} is not allowed.");
    }

    @Test
    void fileModeMayAllowItExplicitly() throws Exception {
        assertThat(start(ConfigSource.FILE, true).get().routes()).hasSize(1);
    }

    @Test
    void databaseModeNeverAllowsIt() {
        assertThatThrownBy(() -> start(ConfigSource.DATABASE, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("only allowed with omb.config.source=file");
    }
}
