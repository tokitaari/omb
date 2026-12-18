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
 * Form editing in the web UI changes the draft text. The tests add, change and remove routes, and
 * SMB, Service Bus, RabbitMQ and IBM MQ connections, also with TLS.
 * See docs/testing/test-catalog.md (T-63, T-84, T-94, T-220).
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
    void ownMessageErrorClassesSurviveTheRouteForm() {
        DraftEditor.Edit edit = editor.putRoute(DRAFT, ConfigFormat.YAML, "first", fields(
                "id", "first", "source.type", "rabbitmq", "source.queue", "a",
                "target.type", "rabbitmq", "target.queue", "b",
                "redelivery.max-redeliveries", "3",
                "redelivery.dead-letter-immediately-on", "java.lang.NumberFormatException, java.time.DateTimeException",
                "dead-letter.type", "rabbitmq", "dead-letter.queue", "dlq"));
        assertThat(edit.errors()).isEmpty();
        assertThat(editor.routeFields(edit.text(), ConfigFormat.YAML, "first"))
                .containsEntry("redelivery.dead-letter-immediately-on",
                        "java.lang.NumberFormatException, java.time.DateTimeException");
        assertThat(new io.github.tokitaari.omb.config.ConfigCodec().read(edit.text(), ConfigFormat.YAML).config()
                .routes().get(0).redelivery().deadLetterImmediatelyOn())
                .containsExactly("java.lang.NumberFormatException", "java.time.DateTimeException");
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

    /** T-220 */
    @Test
    void editsTheDoneRetentionOfAnSmbSource() {
        DraftEditor.Edit edit = editor.putRoute(DRAFT, ConfigFormat.YAML, "", fields(
                "id", "files", "source.type", "smb", "source.connection", "nas", "source.directory", "out",
                "source.after-read", "move", "source.done-retention", "30d",
                "target.type", "rabbitmq", "target.queue", "x", "target.done-retention", "7d"));
        assertThat(edit.errors()).isEmpty();
        assertThat(edit.text()).contains("done-retention: 30d").doesNotContain("7d");
        assertThat(editor.routeFields(edit.text(), ConfigFormat.YAML, "files"))
                .containsEntry("source.done-retention", "30d");
    }

    @Test
    void dropsFieldsThatDoNotBelongToTheEndpointType() {
        // The form always sends each field, for example the message format of a RabbitMQ target.
        DraftEditor.Edit edit = editor.putRoute(DRAFT, ConfigFormat.YAML, "", fields(
                "id", "third", "source.type", "rabbitmq", "source.queue", "q", "source.after-read", "move",
                "source.connection", "", "target.type", "rabbitmq", "target.queue", "x",
                "target.message-format", "mqstr", "target.directory", "ignored",
                "dead-letter.type", "", "dead-letter.message-format", "mqstr", "dead-letter.after-read", "move"));
        assertThat(edit.errors()).isEmpty();
        assertThat(edit.text()).doesNotContain("ignored").doesNotContain("dead-letter");
    }

    @Test
    void editsNamedRabbitMqAndIbmMqConnectionsAndRoutesThatUseThem() {
        DraftEditor.Edit rabbit = editor.putRabbitMq(DRAFT, ConfigFormat.YAML, "", fields(
                "name", "partner", "host", "rmq", "port", "", "virtual-host", "", "username", "omb",
                "password", "${OMB_RABBITMQ_PARTNER_PASSWORD}"));
        assertThat(rabbit.errors()).isEmpty();
        assertThat(rabbit.text()).contains("rabbitmq:", "connections:", "partner:", "host: rmq");
        DraftEditor.Edit mq = editor.putIbmMq(rabbit.text(), ConfigFormat.YAML, "", fields(
                "name", "central", "queue-manager", "QM2", "channel", "DEV.APP.SVRCONN", "conn-name", "mq2(1414)",
                "user", "app", "password", "${OMB_IBMMQ_CENTRAL_PASSWORD}"));
        assertThat(mq.errors()).isEmpty();
        assertThat(editor.rabbitMqFields(mq.text(), ConfigFormat.YAML, "partner"))
                .containsEntry("name", "partner").containsEntry("host", "rmq").containsEntry("username", "omb");
        assertThat(editor.ibmMqFields(mq.text(), ConfigFormat.YAML, "central"))
                .containsEntry("name", "central").containsEntry("conn-name", "mq2(1414)");

        // The connection field of RabbitMQ and IBM MQ endpoints is kept; empty means the default connection.
        DraftEditor.Edit route = editor.putRoute(mq.text(), ConfigFormat.YAML, "", fields(
                "id", "named", "source.type", "ibmmq", "source.connection", "central", "source.queue", "IN",
                "target.type", "rabbitmq", "target.connection", "partner", "target.queue", "out",
                "redelivery.max-redeliveries", "3",
                "dead-letter.type", "rabbitmq", "dead-letter.connection", "", "dead-letter.queue", "dlq"));
        assertThat(route.errors()).isEmpty();
        assertThat(editor.routeFields(route.text(), ConfigFormat.YAML, "named"))
                .containsEntry("source.connection", "central").containsEntry("target.connection", "partner")
                .doesNotContainKey("dead-letter.connection");

        // Renaming keeps the other connection; removing one in use is refused.
        DraftEditor.Edit renamed = editor.putRabbitMq(mq.text(), ConfigFormat.YAML, "partner", fields(
                "name", "partner2", "host", "rmq", "username", "omb"));
        assertThat(renamed.errors()).isEmpty();
        assertThat(renamed.text()).contains("partner2:").doesNotContain("partner:");
        DraftEditor.Edit inUse = editor.removeIbmMq(route.text(), ConfigFormat.YAML, "central");
        assertThat(inUse.errors()).anySatisfy(e -> assertThat(e).contains("unknown ibmmq connection 'central'"));
        assertThat(inUse.text()).isEqualTo(route.text());
        DraftEditor.Edit removed = editor.removeRabbitMq(editor.removeIbmMq(mq.text(), ConfigFormat.YAML, "central")
                .text(), ConfigFormat.YAML, "partner");
        assertThat(removed.errors()).isEmpty();
        assertThat(removed.text()).doesNotContain("partner", "central", "connections");
    }

    @Test
    void refusesTheReservedNameDefault() {
        DraftEditor.Edit edit = editor.putRabbitMq(DRAFT, ConfigFormat.YAML, "", fields(
                "name", "default", "host", "rmq", "username", "omb"));
        assertThat(edit.errors()).anySatisfy(e -> assertThat(e).contains("the name 'default' is reserved"));
        assertThat(edit.text()).isEqualTo(DRAFT);
    }

    @Test
    void editsTheTlsSettingsOfRabbitMqAndIbmMqConnections() {
        // The form sends a TLS mode (off, on, kept but switched off) and a checkbox for host name verification.
        DraftEditor.Edit on = editor.putRabbitMq(DRAFT, ConfigFormat.YAML, "", fields(
                "name", "partner", "host", "rmq", "port", "5671", "username", "omb",
                "tls", "on", "tls.ca", "/etc/omb/tls/partner/ca.crt", "tls.truststore", "",
                "tls.certificate", "/etc/omb/tls/partner/tls.crt", "tls.private-key", "/etc/omb/tls/partner/tls.key",
                "tls.private-key-password", "", "tls.keystore", "", "tls.keystore-password", ""));
        assertThat(on.errors()).isEmpty();
        assertThat(on.text()).contains("tls:", "ca: /etc/omb/tls/partner/ca.crt", "private-key: /etc/omb/tls/partner/tls.key",
                "verify-hostname: false").doesNotContain("enabled");
        DraftEditor.Edit verified = editor.putRabbitMq(DRAFT, ConfigFormat.YAML, "", fields(
                "name", "partner", "host", "rmq", "username", "omb",
                "tls", "on", "tls.ca", "/ca.crt", "tls.verify-hostname", "true"));
        assertThat(verified.text()).contains("ca: /ca.crt").doesNotContain("verify-hostname");

        // Reading the form back: TLS on, the checkbox reflects the default.
        assertThat(editor.rabbitMqFields(verified.text(), ConfigFormat.YAML, "partner"))
                .containsEntry("tls", "on").containsEntry("tls.ca", "/ca.crt").containsEntry("tls.verify-hostname", "true");
        assertThat(editor.rabbitMqFields(on.text(), ConfigFormat.YAML, "partner"))
                .containsEntry("tls", "on").containsEntry("tls.verify-hostname", "false");

        // Off leaves out the whole block, even with filled fields; "kept" keeps them with enabled: false.
        DraftEditor.Edit off = editor.putRabbitMq(on.text(), ConfigFormat.YAML, "partner", fields(
                "name", "partner", "host", "rmq", "username", "omb", "tls", "off", "tls.ca", "/ca.crt"));
        assertThat(off.text()).doesNotContain("tls", "ca.crt");
        assertThat(editor.rabbitMqFields(off.text(), ConfigFormat.YAML, "partner")).containsEntry("tls", "off");
        DraftEditor.Edit kept = editor.putRabbitMq(on.text(), ConfigFormat.YAML, "partner", fields(
                "name", "partner", "host", "rmq", "username", "omb", "tls", "kept", "tls.ca", "/ca.crt",
                "tls.verify-hostname", "true"));
        assertThat(kept.text()).contains("enabled: false", "ca: /ca.crt");
        assertThat(editor.rabbitMqFields(kept.text(), ConfigFormat.YAML, "partner")).containsEntry("tls", "kept");

        // IBM MQ: cipher suite and peer name; without cipher suite the model refuses TLS.
        DraftEditor.Edit mq = editor.putIbmMq(DRAFT, ConfigFormat.YAML, "", fields(
                "name", "central", "queue-manager", "QM2", "channel", "CH", "conn-name", "mq2(1414)",
                "tls", "on", "tls.truststore", "/t.p12", "tls.truststore-password", "${OMB_TLS_TRUST}",
                "tls.verify-hostname", "true", "tls.cipher-suite", "TLS_AES_256_GCM_SHA384", "tls.peer-name", "CN=qm2"));
        assertThat(mq.errors()).isEmpty();
        assertThat(mq.text()).contains("truststore: /t.p12", "cipher-suite: TLS_AES_256_GCM_SHA384", "peer-name: CN=qm2");
        DraftEditor.Edit noCipher = editor.putIbmMq(DRAFT, ConfigFormat.YAML, "", fields(
                "name", "central", "queue-manager", "QM2", "channel", "CH", "conn-name", "mq2(1414)",
                "tls", "on", "tls.ca", "/ca.crt", "tls.verify-hostname", "true"));
        assertThat(noCipher.errors()).anySatisfy(e -> assertThat(e).contains("requires tls.cipher-suite"));
        assertThat(noCipher.text()).isEqualTo(DRAFT);
    }
}
