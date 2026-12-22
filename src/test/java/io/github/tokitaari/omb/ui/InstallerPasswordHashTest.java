package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.security.crypto.factory.PasswordEncoderFactories;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * T-283: the password hash of the installer (deploy/installer/omb_install.py) works for the login.
 * The Python test {@code test_the_hash_has_the_format_of_spring_security} makes the same value.
 */
class InstallerPasswordHashTest {

    private static final String HASH = "{pbkdf2@SpringSecurity_v5_8}30313233343536373839616263646566f88146d465f7cf7f80c0"
            + "5e36f48107fca0c6047818a7a5111b1d1efcdf0ac5d6";

    @Test
    void theBridgeAcceptsTheHashOfTheInstaller() {
        PasswordEncoder encoder = PasswordEncoderFactories.createDelegatingPasswordEncoder();

        assertThat(encoder.matches("secret", HASH)).isTrue();
        assertThat(encoder.matches("Secret", HASH)).isFalse();
    }
}
