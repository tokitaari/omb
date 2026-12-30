package io.github.tokitaari.omb.history;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.UnaryOperator;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Writes the message history to the table OMB_MESSAGE_EVENT.
 *
 * <p>The delivery is more important than the history. When a write fails or is too slow, the
 * bridge writes the record to its log, counts it in {@code omb_message_history_failed_total} and
 * continues. A failed write never causes an exception, because an exception makes the route send
 * the message a second time.
 */
public class MessageHistory implements AutoCloseable {

    /** Prometheus: {@code omb_message_history_failed_total}. */
    public static final String METRIC = "omb.message.history.failed";

    private static final Logger LOG = LoggerFactory.getLogger(MessageHistory.class);
    /** Gets each record if {@code omb.message-history.log} is true, for example for a SIEM. */
    private static final Logger HISTORY = LoggerFactory.getLogger("omb.history");

    static final int MAX_CONNECTIONS = 2;

    private static final int MAX_TEXT = 500;
    private static final int MAX_SHORT_TEXT = 255;

    private final JdbcTemplate jdbc;
    private final MessageHistoryProperties properties;
    private final Counter failed;
    private final Clock clock;
    /**
     * The database can answer much later than the write timeout. Thus a different thread waits for
     * it. A write that hangs keeps its database connection. Two threads use not more than two
     * connections, so the duplicate check of the routes always gets one.
     */
    private final ExecutorService writers = Executors.newFixedThreadPool(MAX_CONNECTIONS, task -> {
        Thread thread = new Thread(task, "omb-message-history");
        thread.setDaemon(true);
        return thread;
    });

    public MessageHistory(JdbcTemplate jdbc, MessageHistoryProperties properties, MeterRegistry meters, Clock clock) {
        // Its own template: the database cancels a slow write, and its connection is free again.
        this.jdbc = new JdbcTemplate(jdbc.getDataSource());
        this.jdbc.setQueryTimeout((int) Math.max(1, Math.ceilDiv(properties.writeTimeout().toMillis(), 1000)));
        this.properties = properties;
        this.clock = clock;
        // Registered at start-up, so the series exists with 0 and alert rules can use increase().
        this.failed = Counter.builder(METRIC)
                .description("Records of the message history that are missing in the database")
                .register(meters);
    }

    /** The current time of the bridge. */
    public Instant now() {
        return Instant.now(clock);
    }

    /** Writes one record. It never causes an exception and waits not longer than the write timeout. */
    public void record(MessageEvent event) {
        write(event, UnaryOperator.identity());
    }

    /**
     * Writes that a dead letter was resent, deleted or expired. The record gets the ids and the
     * source of the message from the record of its dead letter, if there is one.
     *
     * @param newMessageId the new id at the source after a resend, or null
     */
    public void recordDeadLetterAction(MessageEvent.Type type, String routeId, String deadLetterId, String username,
            String newMessageId) {
        MessageEvent event = new MessageEvent(now(), "dead-letter:" + deadLetterId, routeId, type, null, newMessageId,
                null, null, null, null, null, null, deadLetterId, username);
        write(event, this::withOriginal);
    }

    /** The newest record is the correct one: on an SMB share, a dead letter can overwrite a file with the same name. */
    private MessageEvent withOriginal(MessageEvent event) {
        List<MessageEvent> original = jdbc.query("SELECT processing_id, message_id, correlation_id, source, size_bytes"
                        + " FROM OMB_MESSAGE_EVENT WHERE dead_letter_id = ? AND route_id = ? AND event = ?"
                        + " ORDER BY id DESC LIMIT 1",
                (rs, row) -> new MessageEvent(event.at(), rs.getString("processing_id"), event.routeId(), event.type(),
                        rs.getString("message_id"), event.targetMessageId(), rs.getString("correlation_id"),
                        rs.getString("source"), null, rs.getObject("size_bytes", Long.class), null, null,
                        event.deadLetterId(), event.username()),
                text(event.deadLetterId(), MAX_SHORT_TEXT), event.routeId(), MessageEvent.Type.DEAD_LETTERED.value());
        return original.isEmpty() ? event : original.get(0);
    }

    /** Completes the record and writes it to the database and to the log, also if the database does not answer. */
    private void write(MessageEvent event, UnaryOperator<MessageEvent> complete) {
        if (!properties.enabled()) {
            return;
        }
        AtomicReference<MessageEvent> completed = new AtomicReference<>(event);
        insert(completed, complete);
        if (properties.log()) {
            log(completed.get());
        }
    }

    private void insert(AtomicReference<MessageEvent> event, UnaryOperator<MessageEvent> complete) {
        try {
            Future<?> written = writers.submit(() -> {
                event.set(complete.apply(event.get()));
                insert(event.get());
            });
            try {
                written.get(properties.writeTimeout().toMillis(), TimeUnit.MILLISECONDS);
            } catch (TimeoutException e) {
                written.cancel(true);
                failed(event.get(), "no answer from the database within " + properties.writeTimeout());
            } catch (ExecutionException e) {
                failed(event.get(), String.valueOf(e.getCause()));
            } catch (InterruptedException e) {
                // The bridge stops. The write can still succeed, but nobody waits for it.
                Thread.currentThread().interrupt();
                failed(event.get(), "interrupted");
            }
        } catch (RuntimeException e) {
            failed(event.get(), e.toString());
        }
    }

    private void failed(MessageEvent event, String reason) {
        failed.increment();
        LOG.error("Cannot write to the message history: {}. The delivery continues. Record: {}", reason, event);
    }

    private static void log(MessageEvent event) {
        HISTORY.atInfo().setMessage("{} route={} message={} target={}")
                .addArgument(event.type().value()).addArgument(event.routeId())
                .addArgument(event.messageId()).addArgument(event.target())
                .addKeyValue("omb.history.event", event.type().value())
                .addKeyValue("omb.history.route", event.routeId())
                .addKeyValue("omb.history.processing_id", event.processingId())
                .addKeyValue("omb.history.message_id", event.messageId())
                .addKeyValue("omb.history.target_message_id", event.targetMessageId())
                .addKeyValue("omb.history.correlation_id", event.correlationId())
                .addKeyValue("omb.history.source", event.source())
                .addKeyValue("omb.history.target", event.target())
                .addKeyValue("omb.history.size_bytes", event.sizeBytes())
                .addKeyValue("omb.history.attempts", event.attempts())
                .addKeyValue("omb.history.error", event.error())
                .addKeyValue("omb.history.dead_letter_id", event.deadLetterId())
                .addKeyValue("omb.history.user", event.username())
                .log();
    }

    private void insert(MessageEvent event) {
        jdbc.update("INSERT INTO OMB_MESSAGE_EVENT (at, processing_id, route_id, event, message_id, target_message_id,"
                        + " correlation_id, source, target, size_bytes, attempts, error, dead_letter_id, username)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                Timestamp.from(event.at()), text(event.processingId(), 100), event.routeId(), event.type().value(),
                text(event.messageId(), MAX_TEXT), text(event.targetMessageId(), MAX_TEXT),
                text(event.correlationId(), MAX_TEXT), text(event.source(), MAX_TEXT), text(event.target(), MAX_TEXT),
                event.sizeBytes(), event.attempts(), text(event.error(), MAX_SHORT_TEXT),
                text(event.deadLetterId(), MAX_SHORT_TEXT), text(event.username(), MAX_SHORT_TEXT));
    }

    /** Ids come from other systems. PostgreSQL does not accept the character 0, and the columns have a limit. */
    static String text(String value, int max) {
        if (value == null) {
            return null;
        }
        String clean = value.replace("\u0000", "");
        // An incomplete surrogate pair is not valid UTF-8. The encoder replaces it.
        clean = new String(clean.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8);
        if (clean.codePointCount(0, clean.length()) <= max) {
            return clean;
        }
        return clean.substring(0, clean.offsetByCodePoints(0, max));
    }

    @Override
    public void close() {
        writers.shutdown();
    }
}
