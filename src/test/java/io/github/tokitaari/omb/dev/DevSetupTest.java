package io.github.tokitaari.omb.dev;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.Reader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.Yaml;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * The files of the local quick start fit together: Keycloak in docker compose imports the dev
 * realm on the port that {@code config/dev-oidc.yml} names, and RabbitMQ creates every queue that
 * {@code config/example-routes.yml} uses without losing the documented {@code omb} login, and images without an arm64 variant run as
 * amd64 on Apple silicon. See docs/testing/test-catalog.md (T-81).
 */
class DevSetupTest {

    @Test
    @SuppressWarnings("unchecked")
    void keycloakInComposeServesTheDevRealmOnThePortOfTheOidcConfig() throws IOException {
        Map<String, Object> keycloak = service("keycloak");
        Map<String, Object> oidc = yaml(Path.of("config/dev-oidc.yml"));
        Map<String, Object> provider = (Map<String, Object>) path(oidc,
                "spring", "security", "oauth2", "client", "provider", "keycloak");

        assertThat((List<String>) keycloak.get("profiles")).containsExactly("keycloak");
        assertThat((List<String>) keycloak.get("ports")).contains("8180:8080");
        assertThat((List<String>) keycloak.get("volumes"))
                .contains("./dev/keycloak/omb-realm.json:/opt/keycloak/data/import/omb-realm.json:ro");
        assertThat(String.valueOf(keycloak.get("command"))).contains("start-dev", "--import-realm");
        assertThat(Path.of("dev/keycloak/omb-realm.json")).exists();
        assertThat(provider.get("issuer-uri")).isEqualTo("http://localhost:8180/realms/omb");
    }

    @Test
    void rabbitMqInComposeDeclaresEveryQueueOfTheExampleRoutes() throws IOException {
        Map<String, Object> rabbit = service("rabbitmq");
        JsonNode definitions = JsonMapper.builder().build()
                .readTree(Files.readString(Path.of("dev/rabbitmq/definitions.json")));
        List<String> declared = new ArrayList<>();
        for (JsonNode queue : definitions.get("queues")) {
            if (queue.get("durable").asBoolean() && queue.get("vhost").asString().equals("/")) {
                declared.add(queue.get("name").asString());
            }
        }
        List<String> users = new ArrayList<>();
        for (JsonNode user : definitions.get("users")) {
            users.add(user.get("name").asString());
        }
        List<String> permissions = new ArrayList<>();
        for (JsonNode permission : definitions.get("permissions")) {
            permissions.add(permission.get("user").asString() + "@" + permission.get("vhost").asString()
                    + " " + permission.get("configure").asString() + " " + permission.get("write").asString()
                    + " " + permission.get("read").asString());
        }

        assertThat(String.valueOf(rabbit.get("volumes"))).contains("./dev/rabbitmq/");
        assertThat(declared).containsAll(rabbitQueuesOfExampleRoutes()).isNotEmpty();
        // Definitions loaded at boot replace the default user, so they must bring the omb user along.
        assertThat(users).contains("omb");
        assertThat(permissions).contains("omb@/ .* .* .*");
    }

    @Test
    void imagesWithoutAnArmVariantAreRunAsAmd64SoTheyStartOnAppleSilicon() throws IOException {
        // IBM MQ publishes amd64, ppc64le and s390x images only, SQL Server amd64 only: on an Apple
        // silicon Mac, Docker refuses them unless the platform is given (and runs them in Rosetta).
        assertThat(service("ibmmq").get("platform")).isEqualTo("linux/amd64");
        assertThat(service("servicebus-sql").get("platform")).isEqualTo("linux/amd64");
    }

    private static List<String> rabbitQueuesOfExampleRoutes() throws IOException {
        String routes = Files.readString(Path.of("config/example-routes.yml"));
        Matcher matcher = Pattern.compile("type: rabbitmq\\s+queue: (\\S+)").matcher(routes);
        return matcher.results().map(m -> m.group(1)).toList();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> service(String name) throws IOException {
        return (Map<String, Object>) path(yaml(Path.of("docker-compose.yml")), "services", name);
    }

    @SuppressWarnings("unchecked")
    private static Object path(Map<String, Object> root, String... keys) {
        Object node = root;
        for (String key : keys) {
            assertThat(node).as(String.join(".", keys)).isInstanceOf(Map.class);
            node = ((Map<String, Object>) node).get(key);
        }
        assertThat(node).as(String.join(".", keys)).isNotNull();
        return node;
    }

    private static Map<String, Object> yaml(Path file) throws IOException {
        try (Reader reader = Files.newBufferedReader(file)) {
            return new Yaml().load(reader);
        }
    }
}
