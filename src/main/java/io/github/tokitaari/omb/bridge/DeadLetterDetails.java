package io.github.tokitaari.omb.bridge;

import java.time.Clock;
import java.time.Instant;

import io.github.tokitaari.omb.config.BridgeRouteDefinition;
import io.github.tokitaari.omb.config.EndpointDefinition;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.camel.Exchange;
import org.apache.camel.Message;

/**
 * Adds failure details to a message before it is parked in a dead-letter endpoint, and counts dead
 * letters per route.
 *
 * <p>Header names are valid Java identifiers, so IBM MQ keeps them as JMS message properties.
 * RabbitMQ carries them as message headers. Files cannot carry them; the details
 * are then only in the log.
 */
public final class DeadLetterDetails {

    /** Common prefix of all failure-detail headers; {@link ReliableRabbitSender} forwards these. */
    public static final String PREFIX = "ombDeadLetter";
    public static final String ROUTE = PREFIX + "Route";
    public static final String SOURCE = PREFIX + "Source";
    public static final String REASON = PREFIX + "Reason";
    public static final String FAILED_AT = PREFIX + "FailedAt";
    public static final String ATTEMPTS = PREFIX + "Attempts";
    /** Unique id of the dead letter, used to resend or delete exactly this message. */
    public static final String ID = PREFIX + "Id";
    /** Name of the source file, when the message came from an SMB share or SFTP server. */
    public static final String FILE_NAME = PREFIX + "FileName";
    /**
     * Why the message was parked: {@value #KIND_MESSAGE_ERROR} (caused by the message itself, parked
     * after one attempt) or {@value #KIND_RETRIES_EXHAUSTED}.
     */
    public static final String KIND = PREFIX + "Kind";
    public static final String KIND_MESSAGE_ERROR = "message-error";
    public static final String KIND_RETRIES_EXHAUSTED = "retries-exhausted";
    /** Service Bus session of the message at its source, so a resent message returns to its session. */
    public static final String SESSION_ID = PREFIX + "SessionId";

    /** Prometheus: {@code omb_dead_letters_total{route="..."}}. */
    public static final String METRIC = "omb.dead.letters";

    static final int MAX_REASON_LENGTH = 1000;

    /** Exchange property; unlike headers it survives {@code useOriginalMessage()}. */
    static final String ATTEMPTS_PROPERTY = "ombAttempts";

    private final String routeId;
    private final String source;
    private final Counter counter;
    private final Clock clock;
    private final MessageErrors messageErrors;

    public DeadLetterDetails(BridgeRouteDefinition route, MeterRegistry meterRegistry, Clock clock) {
        this.routeId = route.id();
        this.source = describe(route.source());
        // Registered at start-up, so the series exists with 0 and alert rules can use increase().
        this.counter = Counter.builder(METRIC)
                .description("Messages moved to the dead-letter endpoint after all retries failed")
                .tag("route", routeId)
                .register(meterRegistry);
        this.clock = clock;
        this.messageErrors = MessageErrors.of(route.redelivery().deadLetterImmediatelyOn());
    }

    /** Sets the failure-detail headers on the message that is about to be parked. */
    public void addHeaders(Exchange exchange) {
        Message message = exchange.getMessage();
        Throwable failure = exchange.getProperty(Exchange.EXCEPTION_CAUGHT, Throwable.class);
        message.setHeader(ID, java.util.UUID.randomUUID().toString());
        String fileName = message.getHeader(Exchange.FILE_NAME, String.class);
        if (fileName != null) {
            message.setHeader(FILE_NAME, fileName);
        }
        String sessionId = message.getHeader(ServiceBusSender.SESSION_ID_HEADER, String.class);
        if (sessionId != null) {
            message.setHeader(SESSION_ID, sessionId);
        }
        message.setHeader(ROUTE, routeId);
        message.setHeader(SOURCE, source);
        message.setHeader(REASON, reason(failure));
        message.setHeader(KIND, messageErrors.isMessageError(failure) ? KIND_MESSAGE_ERROR : KIND_RETRIES_EXHAUSTED);
        message.setHeader(FAILED_AT, Instant.now(clock).toString());
        message.setHeader(ATTEMPTS, String.valueOf(exchange.getProperty(ATTEMPTS_PROPERTY, 1, Integer.class)));
    }

    /** Called by the error handler before each redelivery; counts the attempt about to be made. */
    public static void recordRedelivery(Exchange exchange) {
        int redelivery = exchange.getMessage().getHeader(Exchange.REDELIVERY_COUNTER, 0, Integer.class);
        exchange.setProperty(ATTEMPTS_PROPERTY, redelivery + 1);
    }

    /** Counts one message as parked; called only after the dead-letter endpoint accepted it. */
    public void count() {
        counter.increment();
    }

    static String describe(EndpointDefinition endpoint) {
        return switch (endpoint.type()) {
            // A named connection is part of the source, for example ibmmq:central:IN. The default connection is not.
            case IBMMQ, RABBITMQ -> endpoint.type().name().toLowerCase() + ":"
                    + (io.github.tokitaari.omb.config.NamedConnections.usesDefault(endpoint) ? ""
                            : io.github.tokitaari.omb.config.NamedConnections.nameOf(endpoint) + ":")
                    + endpoint.queue();
            case SMB, SFTP -> endpoint.type().name().toLowerCase() + ":" + endpoint.connection() + ":" + endpoint.directory();
            case SERVICEBUS -> "servicebus:" + endpoint.connection() + ":" + (endpoint.queue() != null
                    ? endpoint.queue()
                    : endpoint.topic() + (endpoint.subscription() == null ? "" : "/" + endpoint.subscription()));
        };
    }

    static String reason(Throwable failure) {
        if (failure == null) {
            return "unknown";
        }
        String text = failure.toString();
        return text.length() <= MAX_REASON_LENGTH ? text : text.substring(0, MAX_REASON_LENGTH - 3) + "...";
    }
}
