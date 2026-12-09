package io.github.tokitaari.omb.deadletter;

import java.time.Clock;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

import io.github.tokitaari.omb.config.BridgeRouteDefinition;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.ui.AuditLog;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Deletes dead letters older than their route's {@code dead-letter.retention}, by default every
 * hour. Each deletion is written to the audit log (user {@code system}) and counted in
 * {@code omb_dead_letters_expired_total}. Routes without retention keep their dead letters.
 */
public class DeadLetterRetention {

    private static final Logger LOG = LoggerFactory.getLogger(DeadLetterRetention.class);

    static final String METRIC = "omb.dead.letters.expired";

    private final Supplier<OmbProperties> configuration;
    private final DeadLetterService deadLetters;
    private final AuditLog audit;
    private final MeterRegistry meters;
    private final Clock clock;

    public DeadLetterRetention(Supplier<OmbProperties> configuration, DeadLetterService deadLetters, AuditLog audit,
            MeterRegistry meters, Clock clock) {
        this.configuration = configuration;
        this.deadLetters = deadLetters;
        this.audit = audit;
        this.meters = meters;
        this.clock = clock;
    }

    /**
     * Checks every route with a retention.
     *
     * @return the number of deleted dead letters per route, only routes with deletions
     */
    @Scheduled(fixedDelayString = "${omb.dead-letter-retention.interval:1h}",
            initialDelayString = "${omb.dead-letter-retention.initial-delay:5m}")
    public synchronized Map<String, Integer> run() {
        Map<String, Integer> expired = new LinkedHashMap<>();
        for (BridgeRouteDefinition route : configuration.get().routes()) {
            if (route.deadLetter() == null || route.deadLetter().retention() == null) {
                continue;
            }
            Duration retention = route.deadLetter().retention();
            try {
                int count = deadLetters.expire(route.id(), clock.instant().minus(retention));
                if (count > 0) {
                    expired.put(route.id(), count);
                    Counter.builder(METRIC).description("Dead letters deleted because their retention passed")
                            .tag("route", route.id()).register(meters).increment(count);
                    audit.record("system", "dead-letter.expire", route.id(), null, true,
                            count + (count == 1 ? " dead letter" : " dead letters") + " older than "
                                    + io.github.tokitaari.omb.config.ConfigCodec.duration(retention) + " deleted");
                }
            } catch (RuntimeException e) {
                LOG.error("Deleting expired dead letters of route {} failed", route.id(), e);
                audit.record("system", "dead-letter.expire", route.id(), null, false, e.getMessage());
            }
        }
        return expired;
    }
}
