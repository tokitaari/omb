package io.github.tokitaari.omb.history;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.AbstractDataSource;

/**
 * A history write that fails or hangs never stops a delivery. See docs/testing/test-catalog.md
 * (T-360, T-361).
 */
class MessageHistoryTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();

    /** A database that behaves like the given action when the bridge asks for a connection. */
    private MessageHistory history(MessageHistoryProperties properties, Connector connector) {
        JdbcTemplate jdbc = new JdbcTemplate(new AbstractDataSource() {
            @Override
            public Connection getConnection() throws SQLException {
                return connector.connect();
            }

            @Override
            public Connection getConnection(String username, String password) throws SQLException {
                return connector.connect();
            }
        }, true);
        return new MessageHistory(jdbc, properties, meters, Clock.systemUTC());
    }

    private interface Connector {
        Connection connect() throws SQLException;
    }

    private static MessageHistoryProperties settings(Boolean enabled, Duration timeout) {
        return new MessageHistoryProperties(enabled, null, null, timeout, null);
    }

    private static MessageEvent event() {
        return new MessageEvent(Instant.now(), "p", "r", MessageEvent.Type.DELIVERED, "id", null, null, "s", "t", 1L, 1,
                null, null, null);
    }

    private double failures() {
        return meters.get(MessageHistory.METRIC).counter().count();
    }

    // T-360 A database error is counted and causes no exception
    @Test
    void aFailedWriteIsCountedAndDoesNotThrow() {
        MessageHistory history = history(settings(true, null), () -> {
            throw new SQLException("database is down");
        });
        assertThat(failures()).isZero();

        history.record(event());
        history.recordDeadLetterAction(MessageEvent.Type.DELETED, "r", "d", "ada", null);

        assertThat(failures()).isEqualTo(2);
    }

    // T-360 A database that does not answer delays the message only for the write timeout
    @Test
    void aHangingWriteStopsAfterTheTimeout() {
        CountDownLatch never = new CountDownLatch(1);
        MessageHistory history = history(settings(true, Duration.ofMillis(200)), () -> {
            try {
                never.await();
            } catch (InterruptedException e) {
                throw new SQLException("interrupted", e);
            }
            return null;
        });
        long start = System.nanoTime();

        history.record(event());

        assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofMillis(200), Duration.ofSeconds(2));
        assertThat(failures()).isEqualTo(1);
    }

    // T-360 A write after the stop of the bridge causes no exception
    @Test
    void aWriteAfterCloseIsCounted() {
        MessageHistory history = history(settings(true, null), () -> null);
        history.close();

        history.record(event());

        assertThat(failures()).isEqualTo(1);
    }

    // T-361 The history can be switched off
    @Test
    void theHistoryCanBeSwitchedOff() {
        AtomicInteger connections = new AtomicInteger();
        MessageHistory history = history(settings(false, null), () -> {
            connections.incrementAndGet();
            throw new SQLException("must not be called");
        });

        history.record(event());
        history.recordDeadLetterAction(MessageEvent.Type.DELETED, "r", "d", "ada", null);

        assertThat(connections).hasValue(0);
        assertThat(failures()).isZero();
    }

    // T-361 Default settings and refused settings
    @Test
    void settings() {
        MessageHistoryProperties defaults = new MessageHistoryProperties(null, null, null, null, null);
        assertThat(defaults.enabled()).isTrue();
        assertThat(defaults.log()).isFalse();
        assertThat(defaults.retention()).isEqualTo(Duration.ofDays(90));
        assertThat(defaults.writeTimeout()).isEqualTo(Duration.ofSeconds(2));
        assertThatThrownBy(() -> new MessageHistoryProperties(null, Duration.ZERO, null, null, null))
                .hasMessageContaining("omb.message-history.retention");
        assertThatThrownBy(() -> new MessageHistoryProperties(null, null, null, Duration.ofSeconds(-1), null))
                .hasMessageContaining("omb.message-history.write-timeout");
    }

    // T-360 Ids from other systems cannot make the write fail
    @Test
    void textsFitTheColumns() {
        assertThat(MessageHistory.text(null, 5)).isNull();
        assertThat(MessageHistory.text("a\u0000b", 5)).isEqualTo("ab");
        assertThat(MessageHistory.text("abcdef", 5)).isEqualTo("abcde");
        assertThat(MessageHistory.text("\uD83D\uDE00".repeat(6), 5)).isEqualTo("\uD83D\uDE00".repeat(5));
        assertThat(MessageHistory.text("x\uD83D", 5)).isEqualTo("x?");
    }
}
