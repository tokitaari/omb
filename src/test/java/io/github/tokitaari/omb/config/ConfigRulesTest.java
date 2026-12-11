package io.github.tokitaari.omb.config;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * Rules for configuration that is edited at runtime: no plain-text passwords, and every
 * referenced variable must exist. See docs/testing/test-catalog.md (T-50).
 */
class ConfigRulesTest {

    private final MockEnvironment environment = new MockEnvironment().withProperty("OMB_SMB_NAS_PASSWORD", "s3cret");
    private final ConfigRules rules = new ConfigRules(environment);

    private static OmbProperties withPassword(String password) {
        return new OmbProperties(List.of(), Map.of("nas",
                new SmbConnection("nas.example", null, "Shared", "omb", password, null)));
    }

    @Test
    void passwordsMustBeReferencesToVariables() {
        assertThat(rules.check(withPassword("${OMB_SMB_NAS_PASSWORD}"))).isEmpty();
        assertThat(rules.check(withPassword(null))).isEmpty();
        assertThat(rules.check(withPassword("s3cret")))
                .containsExactly("omb.smb.nas.password: write a reference such as ${OMB_SMB_NAS_PASSWORD} "
                        + "and put the password into the Kubernetes Secret, not the password itself");
    }

    @Test
    void referencedVariablesMustExist() {
        assertThat(rules.check(withPassword("${OMB_SMB_OTHER_PASSWORD}")))
                .containsExactly("omb.smb.nas.password: variable OMB_SMB_OTHER_PASSWORD is not set");
    }

    @Test
    void resolvesReferencesForTheRunningBridge() {
        OmbProperties resolved = rules.resolve(withPassword("${OMB_SMB_NAS_PASSWORD}"));
        assertThat(resolved.smb().get("nas").password()).isEqualTo("s3cret");
    }

    @Test
    void masksPasswordsThatAreNotReferences() {
        assertThat(ConfigRules.maskPasswords(withPassword("s3cret")).smb().get("nas").password()).isEqualTo("******");
        assertThat(ConfigRules.maskPasswords(withPassword("${X}")).smb().get("nas").password()).isEqualTo("${X}");
    }

    private OmbProperties withConnectionString(String connectionString) {
        return new OmbProperties(List.of(), Map.of(), Map.of("azure", new ServiceBusConnection(connectionString, null)));
    }

    @Test
    void serviceBusConnectionStringsMustBeReferencesToExistingVariables() {
        environment.setProperty("OMB_SERVICEBUS_AZURE_CONNECTION_STRING", "Endpoint=sb://x/;SharedAccessKey=k");
        assertThat(rules.check(withConnectionString("${OMB_SERVICEBUS_AZURE_CONNECTION_STRING}"))).isEmpty();
        assertThat(rules.check(withConnectionString("Endpoint=sb://x/;SharedAccessKey=k")))
                .containsExactly("omb.servicebus.azure.connection-string: write a reference such as "
                        + "${OMB_SERVICEBUS_AZURE_CONNECTION_STRING} and put the connection string into the "
                        + "Kubernetes Secret, not the connection string itself");
        assertThat(rules.check(withConnectionString("${OMB_SB_OTHER}")))
                .containsExactly("omb.servicebus.azure.connection-string: variable OMB_SB_OTHER is not set");
    }

    @Test
    void resolvesAndMasksServiceBusConnectionStrings() {
        environment.setProperty("OMB_SB", "Endpoint=sb://x/;SharedAccessKey=k");
        assertThat(rules.resolve(withConnectionString("${OMB_SB}")).servicebus().get("azure").connectionString())
                .isEqualTo("Endpoint=sb://x/;SharedAccessKey=k");
        assertThat(ConfigRules.maskPasswords(withConnectionString("Endpoint=sb://x/;SharedAccessKey=k"))
                .servicebus().get("azure").connectionString()).isEqualTo("******");
        OmbProperties entraId = new OmbProperties(List.of(), Map.of(),
                Map.of("azure", new ServiceBusConnection(null, "contoso.servicebus.windows.net")));
        assertThat(rules.check(entraId)).isEmpty();
        assertThat(rules.resolve(entraId).servicebus().get("azure").namespace()).isEqualTo("contoso.servicebus.windows.net");
    }

    @Test
    void placeholdersOutsidePasswordsAndExpressionsAreRefused() {
        // Stored configurations are not resolved by Spring, so ${HOST} would stay literal text.
        OmbProperties config = new ConfigCodec().read("""
                omb:
                  smb:
                    nas: {host: "${SMB_HOST}", share: s, username: u, password: "${OMB_SMB_NAS_PASSWORD}"}
                  routes:
                    - id: r1
                      source: {type: rabbitmq, queue: "${QUEUE}"}
                      target: {type: smb, connection: nas, directory: in, file-name: "${header.name}.txt"}
                      filter: "${header.type} == 'order'"
                """, ConfigFormat.YAML).config();
        assertThat(rules.check(config)).containsExactlyInAnyOrder(
                "omb.smb.nas.host: placeholders such as ${...} are only resolved in password and connection-string",
                "omb.routes[0].source.queue: placeholders such as ${...} are only resolved in password and connection-string");
    }

    private static final String BROKER_ROUTES = """
            omb:
              rabbitmq:
                connections:
                  partner: {host: rmq.partner, username: omb}
              smb:
                nas: {host: nas, share: s, username: u}
              routes:
                - id: smb-only
                  source: {type: smb, connection: nas, directory: in}
                  target: {type: smb, connection: nas, directory: out}
                - id: rabbit-default
                  source: {type: rabbitmq, queue: in}
                  target: {type: smb, connection: nas, directory: out2}
                - id: rabbit-named
                  source: {type: rabbitmq, connection: partner, queue: in}
                  target: {type: ibmmq, connection: default, queue: OUT}
                  redelivery: {max-redeliveries: 1}
                  dead-letter: {type: smb, connection: nas, directory: dlq}
            """;

    /** T-135: endpoints on a switched-off default RabbitMQ or IBM MQ connection are refused. */
    @Test
    void endpointsOnASwitchedOffDefaultConnectionAreRefused() {
        OmbProperties config = new ConfigCodec().read(BROKER_ROUTES, ConfigFormat.YAML).config();
        assertThat(rules.check(config)).isEmpty();
        assertThat(rules.checkDefaultConnections(config)).isEmpty();

        environment.setProperty("omb.rabbitmq.enabled", "false");
        environment.setProperty("omb.ibmmq.enabled", "false");
        List<String> expected = List.of(
                "omb.routes[1].source: uses the default RabbitMQ connection, which is switched off"
                        + " (omb.rabbitmq.enabled=false); name a connection under omb.rabbitmq.connections",
                "omb.routes[2].target: uses the default IBM MQ connection, which is switched off"
                        + " (omb.ibmmq.enabled=false); name a connection under omb.ibmmq.connections");
        assertThat(rules.check(config)).containsExactlyElementsOf(expected);
        assertThat(rules.checkDefaultConnections(config)).containsExactlyElementsOf(expected);

        environment.setProperty("omb.ibmmq.enabled", "true");
        assertThat(rules.check(config)).containsExactly(expected.get(0));
        assertThat(DefaultConnections.of(environment)).isEqualTo(new DefaultConnections(false, true));
        assertThat(DefaultConnections.of(new MockEnvironment())).isEqualTo(new DefaultConnections(true, true));
    }
}
