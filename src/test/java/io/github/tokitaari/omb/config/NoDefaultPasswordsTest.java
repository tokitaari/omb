package io.github.tokitaari.omb.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.FileSystemResource;

/**
 * The built-in configuration has no fallback passwords: a missing database password stops the start,
 * and a missing broker password stays empty (a bridge whose default RabbitMQ or IBM MQ connection is
 * switched off needs none), so no well-known password is ever used. The local development passwords
 * live in config/dev-local.yml.
 * See docs/testing/test-catalog.md (T-153).
 */
class NoDefaultPasswordsTest {

    private static final List<String> PASSWORDS = List.of("spring.datasource.password", "spring.rabbitmq.password",
            "omb.ibmmq.password");

    private static PropertySource<?> load(org.springframework.core.io.Resource resource) throws IOException {
        return new YamlPropertySourceLoader().load(resource.getFilename(), resource).get(0);
    }

    @Test
    void applicationYmlNamesTheVariablesWithoutFallback() throws IOException {
        PropertySource<?> builtIn = load(new ClassPathResource("application.yml"));
        assertThat(PASSWORDS).extracting(key -> String.valueOf(builtIn.getProperty(key)))
                .containsExactly("${OMB_DB_PASSWORD}", "${RABBITMQ_PASSWORD:}", "${IBMMQ_PASSWORD:}");
    }

    @Test
    void theLocalDevelopmentFileProvidesThePasswordsOfTheComposeStack() throws IOException {
        PropertySource<?> dev = load(new FileSystemResource("config/dev-local.yml"));
        assertThat(PASSWORDS).extracting(key -> String.valueOf(dev.getProperty(key)))
                .containsOnly("omb-secret");
    }
}
