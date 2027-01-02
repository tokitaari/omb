package io.github.tokitaari.omb.bridge;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Supplier;

import io.github.tokitaari.omb.config.BridgeRouteDefinition;
import io.github.tokitaari.omb.config.ConfigCodec;
import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.files.FileShare;
import io.github.tokitaari.omb.ui.AuditLog;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Deletes moved files of SMB and SFTP sources with a {@code done-retention}, by default every hour. Such a
 * source moves a delivered file to {@code .done/<yyyy-MM-dd>/<HH>/} (the day and hour in the time
 * zone of the bridge). A day folder, with its hour folders, is deleted when its last day is older
 * than the retention. Day folders without hour folders come from a bridge before 0.3.9. Files directly in
 * {@code .done} (moved by a bridge before 0.3.7) are deleted when their last write is older. Other
 * folders stay. Each deletion is written to the audit log (user {@code system}) and counted in
 * {@code omb_done_files_expired_total}.
 */
public class DoneRetention {

    private static final Logger LOG = LoggerFactory.getLogger(DoneRetention.class);

    /** The folder of moved files, in the source directory. */
    static final String DONE = ".done";

    /** The name of a day folder, as a Camel date pattern and a java.time pattern. */
    static final String DAY_PATTERN = "yyyy-MM-dd";

    static final String METRIC = "omb.done.files.expired";

    private static final DateTimeFormatter DAY = DateTimeFormatter.ofPattern("uuuu-MM-dd");

    private final Supplier<OmbProperties> configuration;
    private final AuditLog audit;
    private final MeterRegistry meters;
    private final Clock clock;

    public DoneRetention(Supplier<OmbProperties> configuration, AuditLog audit, MeterRegistry meters, Clock clock) {
        this.configuration = configuration;
        this.audit = audit;
        this.meters = meters;
        this.clock = clock;
    }

    /**
     * Checks every source with a done-retention.
     *
     * @return the number of deleted files per route, only routes with deletions
     */
    @Scheduled(fixedDelayString = "${omb.done-retention.interval:1h}",
            initialDelayString = "${omb.done-retention.initial-delay:5m}")
    public synchronized Map<String, Integer> run() {
        Map<String, Integer> expired = new LinkedHashMap<>();
        OmbProperties properties = configuration.get();
        for (BridgeRouteDefinition route : properties.routes()) {
            EndpointDefinition source = route.source();
            if (!source.type().isDirectory() || source.doneRetention() == null) {
                continue;
            }
            Duration retention = source.doneRetention();
            try {
                int count = expire(properties, source, clock.instant().minus(retention));
                if (count > 0) {
                    expired.put(route.id(), count);
                    Counter.builder(METRIC).description("Moved files deleted because their done-retention passed")
                            .tag("route", route.id()).register(meters).increment(count);
                    audit.record("system", "done.expire", route.id(), null, true,
                            count + (count == 1 ? " file" : " files") + " in " + DONE + " older than "
                                    + ConfigCodec.duration(retention) + " deleted");
                }
            } catch (RuntimeException e) {
                LOG.error("Deleting old files in {} of route {} failed", DONE, route.id(), e);
                audit.record("system", "done.expire", route.id(), null, false, e.getMessage());
            }
        }
        return expired;
    }

    /** Deletes what is older than the limit and returns the number of deleted files. */
    private int expire(OmbProperties properties, EndpointDefinition source, Instant limit) {
        String done = FileShare.join(FileShare.directory(source), DONE);
        try (FileShare share = FileShare.open(properties, source)) {
            if (!share.folderExists(done)) {
                return 0;
            }
            int count = 0;
            for (FileShare.Entry entry : share.list(done)) {
                String path = FileShare.join(done, entry.name());
                if (entry.folder()) {
                    LocalDate day = day(entry.name());
                    // The folder holds files of this whole day: it is old only after its last moment.
                    if (day != null && !day.plusDays(1).atStartOfDay(clock.getZone()).toInstant().isAfter(limit)) {
                        int files = countFiles(share, path);
                        share.deleteFolder(path);
                        count += files;
                    }
                } else if (entry.written().isBefore(limit)) {
                    share.delete(path);
                    count++;
                }
            }
            return count;
        }
    }

    private static int countFiles(FileShare share, String path) {
        int count = 0;
        for (FileShare.Entry entry : share.list(path)) {
            count += entry.folder() ? countFiles(share, FileShare.join(path, entry.name())) : 1;
        }
        return count;
    }

    /** The day of a day folder, or null for another name (also . and ..). */
    static LocalDate day(String name) {
        if (name.length() != 10) {
            return null;
        }
        try {
            return LocalDate.parse(name, DAY);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
