package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Local users need a slow password hash; plain text and fast hashes are refused at start.
 * See docs/testing/test-catalog.md (T-151).
 */
class UiPropertiesTest {

    @ParameterizedTest
    @ValueSource(strings = {"{bcrypt}$2a$10$UyD50JuzKjFHDOewex2QnOmRMbLQP40iVGISwlMPBRAe8KRsfzVrC",
            "{argon2@SpringSecurity_v5_8}$argon2id$v=19$m=16384,t=2,p=1$abc$def",
            "{pbkdf2@SpringSecurity_v5_8}abcdef", "{scrypt}abcdef", "{argon2}abc", "{pbkdf2}abc"})
    void acceptsSlowHashes(String password) {
        assertThatCode(() -> new UiProperties.LocalUser("ada", password, Set.of(Role.ADMIN)))
                .doesNotThrowAnyException();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{noop}ada-pass", "{sha256}abc", "{MD5}abc", "{SHA-1}abc", "{ldap}abc", "ada-pass",
            "{bcrypt}"})
    void refusesPlainTextAndFastHashes(String password) {
        assertThatThrownBy(() -> new UiProperties.LocalUser("ada", password, Set.of(Role.ADMIN)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessage("omb.ui.users: password of ada must be a bcrypt, argon2, pbkdf2 or scrypt hash with"
                        + " its prefix, for example {bcrypt}$2a$10$... (create one with htpasswd -bnBC 10 \"\" <password> | tr -d ':\\n')");
    }
}
