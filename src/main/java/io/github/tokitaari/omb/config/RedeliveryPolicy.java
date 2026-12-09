package io.github.tokitaari.omb.config;

import java.time.Duration;

/**
 * How often and how fast a failing message is retried before it is moved to the dead-letter
 * endpoint. Retries use exponential back-off from {@code initialDelay} up to {@code maxDelay}.
 *
 * @param maxRedeliveries retries after the first attempt; {@code -1} (default) retries forever
 * @param initialDelay    delay before the first retry, default 1 s
 * @param maxDelay        upper bound for the back-off delay, default 1 min
 */
public record RedeliveryPolicy(Integer maxRedeliveries, Duration initialDelay, Duration maxDelay) {

    public static final RedeliveryPolicy DEFAULT = new RedeliveryPolicy(null, null, null);

    public RedeliveryPolicy {
        maxRedeliveries = maxRedeliveries == null ? -1 : maxRedeliveries;
        initialDelay = initialDelay == null ? Duration.ofSeconds(1) : initialDelay;
        maxDelay = maxDelay == null ? Duration.ofMinutes(1) : maxDelay;
        if (maxRedeliveries < -1) {
            throw new IllegalArgumentException("max-redeliveries must be -1 (forever) or >= 0");
        }
        if (initialDelay.isNegative() || maxDelay.compareTo(initialDelay) < 0) {
            throw new IllegalArgumentException("redelivery delays must satisfy 0 <= initial-delay <= max-delay");
        }
    }

    public boolean retriesForever() {
        return maxRedeliveries == -1;
    }
}
