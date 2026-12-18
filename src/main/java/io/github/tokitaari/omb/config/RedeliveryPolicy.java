package io.github.tokitaari.omb.config;

import java.time.Duration;

/**
 * How often and how fast the bridge retries a failing message before it moves it to the dead-letter
 * endpoint. Retries use exponential back-off from {@code initialDelay} up to {@code maxDelay}.
 *
 * @param maxRedeliveries retries after the first attempt; {@code -1} (default) retries forever
 * @param initialDelay    delay before the first retry, default 1 s
 * @param maxDelay        upper limit for the back-off delay, default 1 min
 * @param deadLetterImmediatelyOn error classes (fully qualified, subclasses included) that the bridge
 *                        parks immediately without retries, as the built-in message errors
 */
public record RedeliveryPolicy(Integer maxRedeliveries, Duration initialDelay, Duration maxDelay,
        java.util.List<String> deadLetterImmediatelyOn) {

    public static final RedeliveryPolicy DEFAULT = new RedeliveryPolicy(null, null, null);

    public RedeliveryPolicy(Integer maxRedeliveries, Duration initialDelay, Duration maxDelay) {
        this(maxRedeliveries, initialDelay, maxDelay, null);
    }

    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public RedeliveryPolicy {
        deadLetterImmediatelyOn = deadLetterImmediatelyOn == null ? java.util.List.of()
                : deadLetterImmediatelyOn.stream().map(name -> name == null ? "" : name.trim()).toList();
        for (String name : deadLetterImmediatelyOn) {
            checkErrorClass(name);
        }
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

    /** Whether the route retries a failing message without limit. */
    public boolean retriesForever() {
        return maxRedeliveries == -1;
    }

    private static void checkErrorClass(String name) {
        if (name.isEmpty()) {
            throw new IllegalArgumentException("redelivery.dead-letter-immediately-on: empty class name");
        }
        Class<?> type;
        try {
            type = Class.forName(name, false, RedeliveryPolicy.class.getClassLoader());
        } catch (ClassNotFoundException | LinkageError e) {
            throw new IllegalArgumentException("redelivery.dead-letter-immediately-on: class '" + name
                    + "' not found (write the full name, for example java.lang.NumberFormatException)");
        }
        if (!Throwable.class.isAssignableFrom(type)) {
            throw new IllegalArgumentException("redelivery.dead-letter-immediately-on: '" + name
                    + "' is not an error class (Throwable)");
        }
    }
}
