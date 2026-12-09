package io.github.tokitaari.omb.configstore;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.tokitaari.omb.config.BridgeRouteDefinition;
import io.github.tokitaari.omb.config.ConfigCodec;
import io.github.tokitaari.omb.config.ConfigFormat;
import org.junit.jupiter.api.Test;

/**
 * Form editing in the web UI changes the draft text: add, change and remove routes, SMB and
 * Service Bus connections. See docs/testing/test-catalog.md (T-63).
 */
class DraftEditorTest {

    private final DraftEditor editor = new DraftEditor(new ConfigCodec());

    private static final String DRAFT = """
            omb:
              smb:
                nas: {host: nas, share: s, username: u, password: "${OMB_SMB_NAS_PASSWORD}"}
              routes:
                - id: first
                  source: {type: rabbitmq, queue: a}
                  target: {type: rabbitmq, queue: b}
                - id: second
                  source: {type: rabbitmq, queue: c}
                  target: {type: smb, connection: nas, directory: in}
            """;

    private static Map<String, String> fields(String... pairs) {
        Map<String, String> fields = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            fields.put(pairs[i], pairs[i + 1]);
        }
        return fields;
    }

    private List<String> ids(String text) {
        return new ConfigCodec().read(text, ConfigFormat.YAML).config().routes().stream()
                .map(BridgeRouteDefinition::id).toList();
    }

    @Test
    void addsARouteAtTheEndAndIgnoresEmptyFields() {
        DraftEditor.Edit edit = editor.putRoute(DRAFT, ConfigFormat.YAML, "", fields(
                "id", "third", "source.type", "ibmmq", "source.queue", "DEV.Q", "source.exchange", "",
                "target.type", "rabbitmq", "target.queue", "out", "filter", "  ", "dead-letter.type", ""));
        assertThat(edit.errors()).isEmpty();
        assertThat(ids(edit.text())).containsExactly("first", "second", "third");
        assertThat(edit.text()).contains("queue: DEV.Q").doesNotContain("filter").doesNotContain("dead-letter");
    }

    @Test
    void changesARouteInPlaceAlsoWhenRenamed() {
        DraftEditor.Edit edit = editor.putRoute(DRAFT, ConfigFormat.YAML, "first", fields(
                "id", "renamed", "source.type", "rabbitmq", "source.queue", "a",
                "target.type", "rabbitmq", "target.queue", "b2",
                "redelivery.max-redeliveries", "3", "redelivery.initial-delay", "2s",
                "dead-letter.type", "rabbitmq", "dead-letter.queue", "dlq"));
        assertThat(edit.errors()).isEmpty();
        assertThat(ids(edit.text())).containsExactly("renamed", "second");
        assertThat(edit.text()).contains("queue: b2", "max-redeliveries: 3", "initial-delay: 2s", "queue: dlq");
    }

    @Test
    void reportsErrorsAndKeepsTheDraft() {
        DraftEditor.Edit missingQueue = editor.putRoute(DRAFT, ConfigFormat.YAML, "", fields(
                "id", "third", "source.type", "rabbitmq", "target.type", "rabbitmq", "target.queue", "x"));
        assertThat(missingQueue.errors()).isNotEmpty();
        assertThat(missingQueue.text()).isEqualTo(DRAFT);

        DraftEditor.Edit duplicate = editor.putRoute(DRAFT, ConfigFormat.YAML, "", fields(
                "id", "second", "source.type", "rabbitmq", "source.queue", "q",
                "target.type", "rabbitmq", "target.queue", "x"));
        assertThat(duplicate.errors()).anySatisfy(e -> assertThat(e).contains("duplicate route id 'second'"));

        DraftEditor.Edit unknownField = editor.putRoute(DRAFT, ConfigFormat.YAML, "", fields("id", "x", "sorce.type", "smb"));
        assertThat(unknownField.errors()).anySatisfy(e -> assertThat(e).contains("sorce"));

        DraftEditor.Edit brokenDraft = editor.putRoute("omb: [", ConfigFormat.YAML, "", fields("id", "x"));
        assertThat(brokenDraft.errors()).anySatisfy(e -> assertThat(e).contains("fix the text first"));
    }

    @Test
    void removesRoutes() {
        DraftEditor.Edit edit = editor.removeRoute(DRAFT, ConfigFormat.YAML, "first");
        assertThat(ids(edit.text())).containsExactly("second");
    }

    @Test
    void formFieldsOfARouteReproduceIt() {
        Map<String, String> second = editor.routeFields(DRAFT, ConfigFormat.YAML, "second");
        assertThat(second).containsEntry("id", "second").containsEntry("target.connection", "nas")
                .containsEntry("target.directory", "in");
        DraftEditor.Edit edit = editor.putRoute(DRAFT, ConfigFormat.YAML, "second", second);
        assertThat(edit.errors()).isEmpty();
        assertThat(new ConfigCodec().read(edit.text(), ConfigFormat.YAML).config())
                .isEqualTo(new ConfigCodec().read(DRAFT, ConfigFormat.YAML).config());
    }

    @Test
    void editsSmbConnectionsAndRefusesToRemoveOneInUse() {
        DraftEditor.Edit added = editor.putSmb(DRAFT, ConfigFormat.YAML, "", fields(
                "name", "archive", "host", "arch", "port", "", "share", "A", "username", "u",
                "password", "${OMB_SMB_ARCHIVE_PASSWORD}", "domain", ""));
        assertThat(added.errors()).isEmpty();
        assertThat(added.text()).contains("archive:", "host: arch");
        assertThat(editor.smbFields(added.text(), ConfigFormat.YAML, "archive")).containsEntry("share", "A");

        DraftEditor.Edit removed = editor.removeSmb(added.text(), ConfigFormat.YAML, "archive");
        assertThat(removed.errors()).isEmpty();
        assertThat(removed.text()).doesNotContain("archive");

        DraftEditor.Edit inUse = editor.removeSmb(DRAFT, ConfigFormat.YAML, "nas");
        assertThat(inUse.errors()).anySatisfy(e -> assertThat(e).contains("unknown smb connection 'nas'"));
        assertThat(inUse.text()).isEqualTo(DRAFT);
    }

    @Test
    void editsServiceBusConnectionsAndRoutes() {
        DraftEditor.Edit connection = editor.putServiceBus(DRAFT, ConfigFormat.YAML, "", fields(
                "name", "azure", "connection-string", "", "namespace", "contoso.servicebus.windows.net"));
        assertThat(connection.errors()).isEmpty();
        assertThat(editor.serviceBusFields(connection.text(), ConfigFormat.YAML, "azure"))
                .containsEntry("name", "azure").containsEntry("namespace", "contoso.servicebus.windows.net");

        // The form sends the fields of every type; only the Service Bus ones are kept.
        DraftEditor.Edit route = editor.putRoute(connection.text(), ConfigFormat.YAML, "", fields(
                "id", "events", "source.type", "servicebus", "source.connection", "azure", "source.topic", "events",
                "source.subscription", "omb", "source.sessions", "true", "source.directory", "ignored",
                "target.type", "servicebus", "target.connection", "azure", "target.queue", "orders",
                "target.topic", "", "target.exchange", "ignored"));
        assertThat(route.errors()).isEmpty();
        assertThat(route.text()).doesNotContain("ignored");
        assertThat(editor.routeFields(route.text(), ConfigFormat.YAML, "events"))
                .containsEntry("source.subscription", "omb").containsEntry("source.sessions", "true")
                .containsEntry("target.queue", "orders");

        DraftEditor.Edit inUse = editor.removeServiceBus(route.text(), ConfigFormat.YAML, "azure");
        assertThat(inUse.errors()).anySatisfy(e -> assertThat(e).contains("unknown servicebus connection 'azure'"));
        DraftEditor.Edit removed = editor.removeServiceBus(connection.text(), ConfigFormat.YAML, "azure");
        assertThat(removed.errors()).isEmpty();
        assertThat(removed.text()).doesNotContain("servicebus");
    }

    @Test
    void keepsTheDraftFormat() {
        String json = new ConfigCodec().write(new ConfigCodec().read(DRAFT, ConfigFormat.YAML).config(), ConfigFormat.JSON);
        DraftEditor.Edit edit = editor.removeRoute(json, ConfigFormat.JSON, "first");
        assertThat(edit.text()).startsWith("{");
    }

    @Test
    void dropsFieldsThatDoNotBelongToTheEndpointType() {
        // The form always sends every field, e.g. the message format of a RabbitMQ target.
        DraftEditor.Edit edit = editor.putRoute(DRAFT, ConfigFormat.YAML, "", fields(
                "id", "third", "source.type", "rabbitmq", "source.queue", "q", "source.after-read", "move",
                "source.connection", "", "target.type", "rabbitmq", "target.queue", "x",
                "target.message-format", "mqstr", "target.directory", "ignored",
                "dead-letter.type", "", "dead-letter.message-format", "mqstr", "dead-letter.after-read", "move"));
        assertThat(edit.errors()).isEmpty();
        assertThat(edit.text()).doesNotContain("ignored").doesNotContain("dead-letter");
    }
}
