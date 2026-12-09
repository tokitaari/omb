package io.github.tokitaari.omb.idempotency;

import java.time.Duration;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings for persistent duplicate detection.
 *
 * @param retention       how long processed message ids are kept, default 7 days; must exceed the
 *                        longest time a message can be redelivered by a source
 * @param cleanupInterval how often expired ids are deleted, default 1 hour
 */
@ConfigurationProperties(prefix = "omb.idempotency")
public record IdempotencyProperties(Duration retention, Duration cleanupInterval) {

    public IdempotencyProperties {
        retention = retention == null ? Duration.ofDays(7) : retention;
        cleanupInterval = cleanupInterval == null ? Duration.ofHours(1) : cleanupInterval;
        if (retention.isNegative() || retention.isZero()) {
            throw new IllegalArgumentException("omb.idempotency.retention must be positive");
        }
    }
}
