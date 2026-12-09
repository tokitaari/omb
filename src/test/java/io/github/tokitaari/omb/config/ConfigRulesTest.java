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
                "omb.smb.nas.host: placeholders such as ${...} are only resolved in password",
                "omb.routes[0].source.queue: placeholders such as ${...} are only resolved in password");
    }
}
