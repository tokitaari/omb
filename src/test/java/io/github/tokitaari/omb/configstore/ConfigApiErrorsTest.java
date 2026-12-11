package io.github.tokitaari.omb.configstore;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

/**
 * An unexpected error of the configuration API answers 500 with a reference to the log line, not
 * with the exception text. See docs/testing/test-catalog.md (T-162).
 */
class ConfigApiErrorsTest {

    @Test
    void unexpectedErrorsAnswerWithAReferenceOnly() {
        ConfigApiController api = new ConfigApiController(null);
        ResponseEntity<Map<String, Object>> answer = api.unexpected(
                new IllegalStateException("connection to jdbc:postgresql://db.internal:5432/omb refused"));

        assertThat(answer.getStatusCode().value()).isEqualTo(500);
        assertThat(String.valueOf(answer.getBody().get("error")))
                .matches("Internal error; the bridge log has the details under reference [0-9a-f-]{36}\\.")
                .doesNotContain("db.internal");
    }
}
