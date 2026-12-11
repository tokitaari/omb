package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

/**
 * Failed logins lock a user name for one client address, and a client address that tries many
 * user names. See docs/testing/test-catalog.md (T-145).
 */
class LoginThrottleTest {

    private final AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2026-12-11T10:00:00Z"));
    private final Clock clock = new Clock() {
        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    };
    private final LoginThrottle throttle = new LoginThrottle(new UiProperties.Login(5, 20, Duration.ofMinutes(15)), clock);

    private void fail(String user, String address, int times) {
        for (int i = 0; i < times; i++) {
            throttle.failed(user, address);
        }
    }

    @Test
    void fiveFailuresLockTheUserNameForThatAddressOnly() {
        fail("ada", "10.0.0.1", 4);
        assertThat(throttle.locked("ada", "10.0.0.1")).isEmpty();
        fail("ada", "10.0.0.1", 1);
        assertThat(throttle.locked("ada", "10.0.0.1")).contains(Duration.ofMinutes(15));
        assertThat(throttle.locked("ADA", "10.0.0.1")).isPresent();
        assertThat(throttle.locked("ada", "10.0.0.2")).isEmpty();
        assertThat(throttle.locked("otto", "10.0.0.1")).isEmpty();
    }

    @Test
    void theLockEndsAfterTheLockDuration() {
        fail("ada", "10.0.0.1", 5);
        now.set(now.get().plus(Duration.ofMinutes(10)));
        assertThat(throttle.locked("ada", "10.0.0.1")).contains(Duration.ofMinutes(5));
        now.set(now.get().plus(Duration.ofMinutes(5)));
        assertThat(throttle.locked("ada", "10.0.0.1")).isEmpty();
        // A new failure after the lock starts counting from one again.
        fail("ada", "10.0.0.1", 1);
        assertThat(throttle.locked("ada", "10.0.0.1")).isEmpty();
    }

    @Test
    void aSuccessfulLoginResetsTheCount() {
        fail("ada", "10.0.0.1", 4);
        throttle.succeeded("ada", "10.0.0.1");
        fail("ada", "10.0.0.1", 4);
        assertThat(throttle.locked("ada", "10.0.0.1")).isEmpty();
    }

    @Test
    void anAddressTryingManyUserNamesIsLockedForAll() {
        for (int i = 0; i < 20; i++) {
            throttle.failed("user" + i, "10.0.0.9");
        }
        assertThat(throttle.locked("someone-else", "10.0.0.9")).isPresent();
        assertThat(throttle.locked("someone-else", "10.0.0.8")).isEmpty();
    }

    @Test
    void failuresOlderThanTheLockDurationAreForgotten() {
        fail("ada", "10.0.0.1", 4);
        now.set(now.get().plus(Duration.ofMinutes(16)));
        fail("ada", "10.0.0.1", 1);
        assertThat(throttle.locked("ada", "10.0.0.1")).isEmpty();
    }

    @Test
    void reportsWhenALockStarts() {
        fail("ada", "10.0.0.1", 4);
        assertThat(throttle.failed("ada", "10.0.0.1")).isTrue();
        assertThat(throttle.failed("ada", "10.0.0.1")).isFalse();
    }
}
