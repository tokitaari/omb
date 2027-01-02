package io.github.tokitaari.omb.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.lang.reflect.RecordComponent;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import com.networknt.schema.InputFormat;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The published JSON schema lets editors check configuration files; it must accept every valid
 * configuration and match the configuration model. See docs/testing/test-catalog.md (T-51).
 */
class ConfigSchemaTest {

    private static final String SCHEMA = "/config-schema/omb-config.schema.json";

    private static Schema schema() throws Exception {
        try (InputStream in = ConfigSchemaTest.class.getResourceAsStream(SCHEMA)) {
            return SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12).getSchema(in);
        }
    }

    @Test
    void acceptsTheShippedExamplesAndCanonicalOutput() throws Exception {
        Schema schema = schema();
        String example = Files.readString(Path.of("config/example-routes.yml"));
        assertThat(schema.validate(example, InputFormat.YAML)).isEmpty();

        ConfigCodec codec = new ConfigCodec();
        OmbProperties config = codec.read(example, ConfigFormat.YAML).config();
        assertThat(schema.validate(codec.write(config, ConfigFormat.JSON), InputFormat.JSON)).isEmpty();
        assertThat(schema.validate(codec.write(config, ConfigFormat.YAML), InputFormat.YAML)).isEmpty();
    }

    @Test
    void rejectsUnknownKeysMissingFieldsAndWrongValues() throws Exception {
        Schema schema = schema();
        assertThat(schema.validate("omb: {routes: [{id: r, source: {type: ibmmq, queue: Q}, taget: {type: ibmmq, queue: Q}}]}",
                InputFormat.YAML)).isNotEmpty();
        assertThat(schema.validate("omb: {routes: [{id: r, source: {type: ibmmq}, target: {type: ibmmq, queue: Q}}]}",
                InputFormat.YAML)).isNotEmpty();
        assertThat(schema.validate("omb: {routes: [{id: r, source: {type: kafka, queue: Q}, target: {type: ibmmq, queue: Q}}]}",
                InputFormat.YAML)).isNotEmpty();
        assertThat(schema.validate("omb: {routes: [{id: 'a b', source: {type: ibmmq, queue: Q}, target: {type: ibmmq, queue: Q}}]}",
                InputFormat.YAML)).isNotEmpty();
    }

    @Test
    void checksServiceBusEndpointsAndConnections() throws Exception {
        Schema schema = schema();
        assertThat(schema.validate("""
                omb:
                  servicebus:
                    azure: {connection-string: "${SB}"}
                    entra: {namespace: contoso.servicebus.windows.net}
                  routes:
                    - id: r
                      source: {type: servicebus, connection: entra, topic: t, subscription: s, sessions: true}
                      target: {type: servicebus, connection: azure, queue: q}
                """, InputFormat.YAML)).isEmpty();
        assertThat(schema.validate("omb: {routes: [{id: r, source: {type: servicebus, connection: a}, target: {type: ibmmq, queue: Q}}]}",
                InputFormat.YAML)).isNotEmpty();
        assertThat(schema.validate("omb: {routes: [{id: r, source: {type: servicebus, connection: a, queue: q, topic: t}, target: {type: ibmmq, queue: Q}}]}",
                InputFormat.YAML)).isNotEmpty();
        assertThat(schema.validate("omb: {servicebus: {a: {connection-string: x, namespace: y}}}", InputFormat.YAML)).isNotEmpty();
        assertThat(schema.validate("omb: {servicebus: {a: {}}}", InputFormat.YAML)).isNotEmpty();
    }

    @Test
    void schemaListsExactlyTheSettingsOfTheConfigurationModel() throws Exception {
        JsonNode root;
        try (InputStream in = ConfigSchemaTest.class.getResourceAsStream(SCHEMA)) {
            root = JsonMapper.builder().build().readTree(in);
        }
        Map<String, Class<?>> defs = Map.of("route", BridgeRouteDefinition.class, "endpoint", EndpointDefinition.class,
                "smbConnection", SmbConnection.class, "sftpConnection", SftpConnection.class, "serviceBusConnection", ServiceBusConnection.class,
                "redelivery", RedeliveryPolicy.class,
                "rabbitmqConnection", RabbitMqConnection.class, "ibmmqConnection", IbmMqConnection.class,
                "tls", TlsSettings.class);
        defs.forEach((def, type) -> assertThat(names(root.path("$defs").path(def).path("properties")))
                .as(def).isEqualTo(components(type)));
        assertThat(names(root.path("properties").path("omb").path("properties"))).isEqualTo(components(OmbProperties.class));
        JsonNode omb = root.path("properties").path("omb").path("properties");
        assertThat(names(omb.path("rabbitmq").path("properties"))).isEqualTo(components(RabbitMqConnections.class));
        assertThat(names(omb.path("ibmmq").path("properties"))).isEqualTo(components(IbmMqConnections.class));
    }

    private static Set<String> names(JsonNode properties) {
        return new TreeSet<>(properties.propertyNames());
    }

    private static Set<String> components(Class<?> type) {
        return Arrays.stream(type.getRecordComponents()).map(RecordComponent::getName).map(ConfigCodec::kebab)
                .collect(Collectors.toCollection(TreeSet::new));
    }

}
