package io.github.tokitaari.omb.history;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings of the message history.
 *
 * @param enabled         whether the bridge records what occurs to each message, default true
 * @param retention       how long the bridge keeps the records, default 90 days
 * @param cleanupInterval how often the bridge deletes old records, default 1 hour
 * @param writeTimeout    the longest time that one record can delay a message, default 2 seconds
 * @param log             whether the logger {@code omb.history} also gets each record, default false
 */
@ConfigurationProperties(prefix = "omb.message-history")
public record MessageHistoryProperties(Boolean enabled, Duration retention, Duration cleanupInterval,
        Duration writeTimeout, Boolean log) {

    public MessageHistoryProperties {
        enabled = enabled == null || enabled;
        retention = retention == null ? Duration.ofDays(90) : retention;
        cleanupInterval = cleanupInterval == null ? Duration.ofHours(1) : cleanupInterval;
        writeTimeout = writeTimeout == null ? Duration.ofSeconds(2) : writeTimeout;
        log = log != null && log;
        if (retention.isNegative() || retention.isZero()) {
            throw new IllegalArgumentException("omb.message-history.retention must be positive");
        }
        if (writeTimeout.isNegative() || writeTimeout.isZero()) {
            throw new IllegalArgumentException("omb.message-history.write-timeout must be positive");
        }
    }
}
