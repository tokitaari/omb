package io.github.tokitaari.omb.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.env.MockEnvironment;

/**
 * SFTP connections and endpoints: the model, reading and writing, and the rules for editing at
 * runtime. See docs/testing/test-catalog.md (T-387 to T-390).
 */
class SftpConfigTest {

    static final String ED25519 = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl";

    private static final String CONFIG = """
            omb:
              sftp:
                partner:
                  host: sftp.partner.example
                  port: 2222
                  username: omb
                  password: ${OMB_SFTP_PARTNER_PASSWORD}
                  private-key: %s
                  private-key-password: ${OMB_SFTP_PARTNER_PRIVATE_KEY_PASSWORD}
                  host-key: HOSTKEY
              routes:
                - id: files
                  source: {type: sftp, connection: partner, directory: out, stable-for: 5s, done-retention: 7d}
                  target: {type: sftp, connection: partner, directory: /data/in, file-name: "${header.x}.txt"}
                  redelivery: {max-redeliveries: 3}
                  dead-letter: {type: sftp, connection: partner, directory: errors, retention: 30d}
            """.replace("HOSTKEY", ED25519);

    private final ConfigCodec codec = new ConfigCodec();

    private static SftpConnection connection(String password, String key, String keyPassword, String hostKey) {
        return new SftpConnection("h", null, "u", password, key, keyPassword, hostKey);
    }

    /** T-387 */
    @Test
    void aConnectionNeedsACredentialAndAValidHostKey() {
        SftpConnection good = connection("p", null, null, ED25519 + " root@server,\n" + ED25519);
        assertThat(good.port()).isEqualTo(22);
        assertThat(good.hostKeys()).hasSize(2).allSatisfy(key -> {
            assertThat(key.type()).isEqualTo("ssh-ed25519");
            assertThat(key.fingerprint()).isEqualTo("SHA256:+DiY3wvvV6TuJJhbpZisF/zLDA0zPMSvHdkr4UvCOqU");
        });
        assertThat(good.toString()).doesNotContain("p]").contains("u@h:22");

        assertThatThrownBy(() -> connection(null, null, null, ED25519))
                .hasMessage("sftp connection requires a password or a private-key");
        assertThatThrownBy(() -> connection("p", null, "x", ED25519))
                .hasMessage("private-key-password applies only with a private-key");
        assertThatThrownBy(() -> connection("p", null, null, " ")).hasMessageContaining("requires a host-key");
        for (String wrong : List.of("SHA256:abc", "sftp.example " + ED25519, "ssh-ed25519 AAAA", ",")) {
            assertThatThrownBy(() -> connection("p", null, null, wrong)).as(wrong)
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("is not a public key");
        }
    }

    private static EndpointDefinition sftp(String directory, java.time.Duration stableFor) {
        return new EndpointDefinition(EndpointType.SFTP, null, null, null, null, "partner", directory, null, null,
                stableFor, null, null, null, null);
    }

    /** T-388 */
    @Test
    void anEndpointNeedsAConnectionAndASafeDirectory() {
        assertThat(sftp("in", null).afterRead()).isEqualTo(AfterRead.MOVE);
        assertThatThrownBy(() -> sftp(" ", null)).hasMessage("sftp endpoint requires a directory");
        assertThatThrownBy(() -> sftp("in?/a", null)).hasMessageContaining("must not contain '?'");
        assertThatThrownBy(() -> sftp("in/../../etc", null)).hasMessageContaining("must not contain '..'");
        assertThatThrownBy(() -> sftp("in\\x", null)).hasMessageContaining("backslash");
        // SFTP file times have full seconds, so a shorter wait can lose a file.
        assertThatThrownBy(() -> sftp("in", java.time.Duration.ofMillis(500)))
                .hasMessageContaining("stable-for must be at least 1s for sftp");
        assertThat(SftpPaths.normalize("//data//in/./x/")).isEqualTo("/data/in/x");
        assertThat(SftpPaths.normalize("in/")).isEqualTo("in");
        assertThat(SftpPaths.normalize(".")).isEmpty();

        EndpointDefinition endpoint = sftp("in", null);
        BridgeRouteDefinition route = new BridgeRouteDefinition("r", endpoint, endpoint, null, null, null, null);
        assertThatThrownBy(() -> new OmbProperties(List.of(route), Map.of(), Map.of())).hasMessage(
                "route 'r' references unknown sftp connection 'partner' (define it under omb.sftp.partner)");
    }

    /** T-388 */
    @Test
    void twoRoutesCannotShareADeadLetterDirectory() {
        String yaml = CONFIG.formatted("/k") + """
                    - id: second
                      source: {type: sftp, connection: partner, directory: two}
                      target: {type: sftp, connection: partner, directory: in}
                      redelivery: {max-redeliveries: 3}
                      dead-letter: {type: sftp, connection: partner, directory: ./errors/}
                """.indent(0);
        assertThat(codec.read(yaml, ConfigFormat.YAML).errors()).anySatisfy(
                e -> assertThat(e).contains("the same SFTP directory"));
        assertThat(codec.read(yaml.replace("./errors/", "Errors"), ConfigFormat.YAML).errors()).isEmpty();
    }

    /** T-389 */
    @Test
    void theConfigurationReadsBackUnchanged() {
        OmbProperties config = codec.read(CONFIG.formatted("/keys/id"), ConfigFormat.YAML).config();
        assertThat(config.sftp().get("partner").port()).isEqualTo(2222);
        for (ConfigFormat format : ConfigFormat.values()) {
            assertThat(codec.read(codec.write(config, format), format).config()).isEqualTo(config);
        }
    }

    /** T-390 */
    @Test
    void passwordsAreReferencesAndTheKeyFileExists(@TempDir Path folder) throws Exception {
        Path key = Files.writeString(folder.resolve("id"), "x");
        MockEnvironment environment = new MockEnvironment().withProperty("OMB_SFTP_PARTNER_PASSWORD", "s1")
                .withProperty("OMB_SFTP_PARTNER_PRIVATE_KEY_PASSWORD", "s2");
        OmbProperties good = codec.read(CONFIG.formatted(key), ConfigFormat.YAML).config();
        assertThat(new ConfigRules(environment).check(good)).isEmpty();
        SftpConnection resolved = new ConfigRules(environment).resolve(good).sftp().get("partner");
        assertThat(resolved.password()).isEqualTo("s1");
        assertThat(resolved.privateKeyPassword()).isEqualTo("s2");

        OmbProperties bad = codec.read(CONFIG.formatted("/no/such/key").replace("${OMB_SFTP_PARTNER_PASSWORD}", "plain"),
                ConfigFormat.YAML).config();
        assertThat(new ConfigRules(new MockEnvironment()).check(bad))
                .anyMatch(e -> e.contains("omb.sftp.partner.password: write a reference such as ${OMB_SFTP_PARTNER_PASSWORD}"))
                .anyMatch(e -> e.startsWith("omb.sftp.partner.private-key-password"))
                .anyMatch(e -> e.contains("file /no/such/key does not exist"));
        assertThat(ConfigRules.maskPasswords(bad).sftp().get("partner").password()).isNotEqualTo("plain");
    }
}
