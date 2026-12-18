package io.github.tokitaari.omb.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.InputStream;
import java.util.List;

import com.networknt.schema.InputFormat;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.junit.jupiter.api.Test;

/**
 * A route can name its own error classes that the bridge parks immediately
 * ({@code redelivery.dead-letter-immediately-on}). The codec refuses unknown names when it reads the
 * configuration. The setting stays the same in YAML, JSON and the schema.
 * See docs/testing/test-catalog.md (T-103).
 */
class MessageErrorConfigTest {

    private final ConfigCodec codec = new ConfigCodec();

    private static final String YAML = """
            omb:
              routes:
                - id: orders
                  source: {type: ibmmq, queue: IN}
                  target: {type: rabbitmq, queue: out}
                  redelivery:
                    max-redeliveries: 3
                    dead-letter-immediately-on: [java.lang.NumberFormatException, java.time.DateTimeException]
                  dead-letter: {type: rabbitmq, queue: dlq}
            """;

    @Test
    void ownErrorClassesAreReadAndWrittenBack() {
        ConfigCodec.Result read = codec.read(YAML, ConfigFormat.YAML);

        assertThat(read.errors()).isEmpty();
        RedeliveryPolicy redelivery = read.config().routes().get(0).redelivery();
        assertThat(redelivery.deadLetterImmediatelyOn())
                .containsExactly("java.lang.NumberFormatException", "java.time.DateTimeException");
        String yaml = codec.write(read.config(), ConfigFormat.YAML);
        assertThat(yaml).contains("dead-letter-immediately-on:");
        assertThat(codec.read(yaml, ConfigFormat.YAML).config()).isEqualTo(read.config());
        assertThat(codec.read(codec.write(read.config(), ConfigFormat.JSON), ConfigFormat.JSON).config())
                .isEqualTo(read.config());
    }

    @Test
    void withoutOwnErrorClassesNothingIsWritten() {
        RedeliveryPolicy policy = new RedeliveryPolicy(3, null, null);

        assertThat(policy.deadLetterImmediatelyOn()).isEmpty();
        assertThat(new RedeliveryPolicy(3, null, null, List.of())).isEqualTo(policy);
        assertThat(RedeliveryPolicy.DEFAULT.deadLetterImmediatelyOn()).isEmpty();
    }

    @Test
    void unknownOrNonErrorClassesAreRefused() {
        assertThatThrownBy(() -> new RedeliveryPolicy(3, null, null, List.of("com.example.NoSuchException")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("dead-letter-immediately-on").hasMessageContaining("com.example.NoSuchException");
        assertThatThrownBy(() -> new RedeliveryPolicy(3, null, null, List.of("java.lang.String")))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("not an error class");
        assertThatThrownBy(() -> new RedeliveryPolicy(3, null, null, List.of(" ")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(codec.read(YAML.replace("java.time.DateTimeException", "Nope"), ConfigFormat.YAML).errors())
                .anySatisfy(error -> assertThat(error).contains("Nope"));
    }

    @Test
    void schemaAcceptsTheSetting() throws Exception {
        try (InputStream in = getClass().getResourceAsStream("/config-schema/omb-config.schema.json")) {
            var schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(in);
            assertThat(schema.validate(YAML, InputFormat.YAML)).isEmpty();
            assertThat(schema.validate(YAML.replace("[java.lang.NumberFormatException, java.time.DateTimeException]", "x"),
                    InputFormat.YAML)).isNotEmpty();
        }
    }
}
