package io.github.tokitaari.omb.dev;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.tokitaari.omb.config.ConfigCodec;
import io.github.tokitaari.omb.config.ConfigFormat;
import io.github.tokitaari.omb.config.ConfigRules;
import io.github.tokitaari.omb.config.OmbProperties;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * The Ansible variables of the network fault test VM agree with the loopback setup.
 * {@code dev/netfault/omb-vm-vars.yml} gives the role omb_rhel the six loopback routes with
 * retries forever, and all connections go to the broker host. See docs/testing/test-catalog.md
 * (T-239).
 */
class NetworkFaultVmVarsTest {

    private static final Path VARS = Path.of("dev/netfault/omb-vm-vars.yml");
    private static final Path RETRY_FOREVER = Path.of("dev/loadtest/routes-retry-forever.yml");

    private static Map<String, Object> vars;
    private static String host;
    private static String config;

    @BeforeAll
    @SuppressWarnings("unchecked")
    static void load() throws IOException {
        vars = (Map<String, Object>) yaml().load(Files.readString(VARS));
        host = (String) vars.get("omb_netfault_broker_host");
        config = ((String) vars.get("omb_config")).replace("{{ omb_netfault_broker_host }}", host);
    }

    private static Yaml yaml() {
        return new Yaml(new SafeConstructor(new LoaderOptions()));
    }

    // T-239 The configuration is valid and passes the rules of the editor
    @Test
    void configIsValidAndPassesTheEditorRules() {
        ConfigCodec.Result result = new ConfigCodec().read(config, ConfigFormat.YAML);
        assertThat(result.errors()).isEmpty();
        MockEnvironment environment = new MockEnvironment()
                .withProperty("OMB_LOOPBACK_SMB_PASSWORD", "omb-secret")
                .withProperty("OMB_LOOPBACK_SB_CONNECTION", "Endpoint=sb://" + host + ":5673;UseDevelopmentEmulator=true;");
        OmbProperties properties = result.config();
        assertThat(new ConfigRules(environment).check(properties)).isEmpty();
        assertThat(properties.smb().values()).allSatisfy(smb -> {
            assertThat(smb.host()).isEqualTo(host);
            assertThat(smb.port()).isEqualTo(1445);
        });
    }

    // T-239 The routes are the loopback routes with retries forever
    @Test
    @SuppressWarnings("unchecked")
    void routesAreTheLoopbackRoutesWithRetriesForever() throws IOException {
        Map<String, Object> vm = (Map<String, Object>) yaml().load(config);
        Map<String, Object> forever = (Map<String, Object>) yaml().load(Files.readString(RETRY_FOREVER));
        Object vmRoutes = ((Map<String, Object>) vm.get("omb")).get("routes");
        Object foreverRoutes = ((Map<String, Object>) forever.get("omb")).get("routes");
        assertThat(vmRoutes).isEqualTo(foreverRoutes);
        assertThat((List<Map<String, Object>>) vmRoutes).hasSize(6).allSatisfy(route ->
                assertThat((Map<String, Object>) route.get("redelivery")).doesNotContainKey("max-redeliveries"));
    }

    // T-239 Brokers, passwords and the settings of the test VM
    @Test
    @SuppressWarnings("unchecked")
    void brokersAreOnTheBrokerHostAndPasswordsComeFromSecrets() {
        Map<String, Object> environment = (Map<String, Object>) vars.get("omb_environment");
        assertThat(environment).containsEntry("RABBITMQ_HOST", "{{ omb_netfault_broker_host }}")
                .containsEntry("IBMMQ_CONN_NAME", "{{ omb_netfault_broker_host }}(1414)");
        Map<String, Object> secrets = (Map<String, Object>) vars.get("omb_secrets");
        assertThat((String) secrets.get("OMB_LOOPBACK_SB_CONNECTION"))
                .startsWith("Endpoint=sb://{{ omb_netfault_broker_host }}:5673;");
        Matcher reference = Pattern.compile("\\$\\{(\\w+)}").matcher(config);
        while (reference.find()) {
            assertThat(secrets).as("secret for ${%s}", reference.group(1)).containsKey(reference.group(1));
        }
        assertThat(config).doesNotContain("password: omb-secret");
        assertThat(vars).containsEntry("omb_database", "container").containsEntry("omb_auto_update", false)
                .containsEntry("omb_management_address", "0.0.0.0");
    }
}
