package io.github.tokitaari.omb.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.HashMap;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * An environment variable that only holds the password of a connection does not define a connection.
 * The names that the guides recommend, such as {@code OMB_SMB_NAS_PASSWORD}, have the form of a
 * setting. Without the rule, Spring makes an incomplete connection from them and the start stops.
 * See docs/testing/test-catalog.md (T-420).
 */
class PasswordVariablesTest {

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(OmbProperties.class)
    static class Bound {
        @Bean
        static PasswordVariables passwordVariables() {
            return new PasswordVariables();
        }
    }

    /** Binds the configuration in the same way as the start of the bridge. */
    private static OmbProperties bind(Map<String, Object> variables, Map<String, Object> file) {
        try (var context = new AnnotationConfigApplicationContext()) {
            StandardEnvironment environment = new StandardEnvironment();
            environment.getPropertySources().replace(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                    new SystemEnvironmentPropertySource(
                            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, variables));
            environment.getPropertySources().addLast(new MapPropertySource("file", file));
            context.setEnvironment(environment);
            context.register(Bound.class);
            context.refresh();
            return context.getBean(OmbProperties.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"OMB_SMB_PASSWORD", "OMB_SMB_NAS_PASSWORD", "OMB_SMB_MY_NAS_PASSWORD",
            "OMB_RABBITMQ_PARTNER_PASSWORD", "OMB_RABBITMQ_CONNECTIONS_EU_PASSWORD",
            "OMB_RABBITMQ_CONNECTIONS_EU_TLS_KEYSTORE_PASSWORD", "OMB_IBMMQ_CONNECTIONS_EU_TLS_KEYSTORE_PASSWORD",
            "OMB_RABBITMQ_PARTNER_KEYSTORE_PASSWORD",
            "OMB_RABBITMQ_TLS_PASSWORD", "OMB_IBMMQ_CENTRAL_PASSWORD", "OMB_IBMMQ_CONNECTIONS_EU_PASSWORD",
            "OMB_IBMMQ_CENTRAL_PRIVATE_KEY_PASSWORD", "OMB_IBMMQ_TLS_PASSWORD"})
    void aPasswordVariableAloneDefinesNoConnection(String variable) {
        OmbProperties config = bind(Map.of(variable, "s3cret"), Map.of());
        assertThat(config.smb()).isEmpty();
        assertThat(config.servicebus()).isEmpty();
        assertThat(config.rabbitmq().connections()).isEmpty();
        assertThat(config.ibmmq().connections()).isEmpty();
    }

    @Test
    void aConnectionInAFileUsesItsPasswordVariable() {
        OmbProperties config = bind(Map.of("OMB_SMB_NAS_PASSWORD", "s3cret", "OMB_SMB_ARCHIVE_PASSWORD", "other"),
                Map.of("omb.smb.nas.host", "nas.local", "omb.smb.nas.share", "Exchange", "omb.smb.nas.username", "omb",
                        "omb.smb.nas.password", "${OMB_SMB_NAS_PASSWORD}"));
        assertThat(config.smb()).containsOnlyKeys("nas");
        assertThat(config.smb().get("nas").password()).isEqualTo("s3cret");
    }

    @Test
    void aNameWithAHyphenUsesItsPasswordVariable() {
        OmbProperties config = bind(Map.of("OMB_SMB_MY_NAS_PASSWORD", "s3cret"),
                Map.of("omb.smb.my-nas.host", "nas.local", "omb.smb.my-nas.share", "Exchange",
                        "omb.smb.my-nas.username", "omb", "omb.smb.my-nas.password", "${OMB_SMB_MY_NAS_PASSWORD}"));
        assertThat(config.smb()).containsOnlyKeys("my-nas");
        assertThat(config.smb().get("my-nas").password()).isEqualTo("s3cret");
    }

    @Test
    void aConnectionStringIsACompleteConnection() {
        OmbProperties config = bind(Map.of("OMB_SERVICEBUS_AZURE_CONNECTION_STRING", "Endpoint=sb://x/"), Map.of());
        assertThat(config.servicebus().get("azure").connectionString()).isEqualTo("Endpoint=sb://x/");
    }

    @Test
    void variablesCanStillDefineACompleteConnection() {
        OmbProperties config = bind(Map.of("OMB_SMB_NAS_HOST", "nas.local", "OMB_SMB_NAS_SHARE", "Exchange",
                "OMB_SMB_NAS_USERNAME", "omb", "OMB_SMB_NAS_PASSWORD", "s3cret"), Map.of());
        assertThat(config.smb().get("nas"))
                .isEqualTo(new SmbConnection("nas.local", 445, "Exchange", "omb", "s3cret", null));
    }

    @Test
    void anIncompleteConnectionStillStopsTheStart() {
        Map<String, Object> inFile = Map.of("omb.smb.nas.password", "x");
        assertThatThrownBy(() -> bind(Map.of(), inFile))
                .rootCause().hasMessage("smb connection requires a host");
        assertThatThrownBy(() -> bind(Map.of("OMB_SMB_NAS_PASSWORD", "x"), inFile))
                .rootCause().hasMessage("smb connection requires a host");

        Map<String, Object> withoutHost = new HashMap<>(Map.of("OMB_SMB_NAS_PASSWORD", "x"));
        withoutHost.put("OMB_SMB_NAS_SHARE", "Exchange");
        assertThatThrownBy(() -> bind(withoutHost, Map.of()))
                .rootCause().hasMessage("smb connection requires a host");
    }

    @Test
    void aRouteWithoutItsConnectionNamesTheMissingConnection() {
        assertThatThrownBy(() -> bind(Map.of("OMB_SMB_NAS_PASSWORD", "x"), Map.of(
                "omb.routes[0].id", "r", "omb.routes[0].source.type", "smb", "omb.routes[0].source.connection", "nas",
                "omb.routes[0].source.directory", "in", "omb.routes[0].target.type", "rabbitmq",
                "omb.routes[0].target.queue", "q")))
                .rootCause().hasMessageContaining("unknown smb connection 'nas' (define it under omb.smb.nas)");
    }
}
