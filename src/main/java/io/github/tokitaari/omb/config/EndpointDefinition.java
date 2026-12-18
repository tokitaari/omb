package io.github.tokitaari.omb.config;

import java.time.Duration;

import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * A source, target or dead-letter endpoint of a bridge route.
 *
 * <p>IBM MQ endpoints need a {@code queue}. RabbitMQ endpoints need a {@code queue}, or (as a
 * target only) an {@code exchange} with a {@code routing-key}. The bridge publishes to a queue
 * through the default exchange and consumes from it directly. SMB endpoints need a
 * {@code connection} (see {@link SmbConnection}) and a {@code directory}. Azure Service Bus
 * endpoints need a {@code connection} (see {@link ServiceBusConnection}) and a {@code queue} or a
 * {@code topic}. A topic source also needs a {@code subscription}.
 *
 * @param type          endpoint kind
 * @param queue         queue name
 * @param exchange      RabbitMQ exchange for publishing; empty or absent means the default exchange
 * @param routingKey    RabbitMQ routing key for publishing
 * @param messageFormat IBM MQ only: how the bridge writes messages; default {@link MessageFormat#MQSTR}
 * @param connection    SMB only: name of the {@link SmbConnection}
 * @param directory     SMB only: directory in the share
 * @param fileName      SMB target only: Camel Simple expression for the file name; default is the
 *                      source file name, or a unique name
 * @param afterRead     SMB source only: what to do with a delivered file; default {@link AfterRead#MOVE}
 * @param stableFor     SMB source only: how long a file must stay the same before the bridge reads it.
 *                      Thus the bridge skips files that are still in work. Absent means
 *                      {@link #DEFAULT_STABLE_FOR}
 * @param retention     dead-letter endpoints only: the bridge deletes dead letters older than this.
 *                      Absent means that the bridge keeps them until a person resends or deletes them
 * @param topic         Service Bus only: topic name, in place of a queue
 * @param subscription  Service Bus topic source only: subscription to read from
 * @param sessions      Service Bus only: the queue or subscription requires sessions. A source then
 *                      reads several sessions in parallel, each one in order. A target writes each
 *                      message with the session id that it came with. If there is none, the target
 *                      uses the route id as session id
 * @param doneRetention SMB source with {@code after-read: move} only: the bridge deletes moved files
 *                      older than this from {@code .done}. Absent means that it keeps them. At least
 *                      1 day, because the files are in a folder for each day
 */
public record EndpointDefinition(
        EndpointType type, String queue, String exchange, String routingKey, MessageFormat messageFormat,
        String connection, String directory, String fileName, AfterRead afterRead, Duration stableFor,
        Duration retention, String topic, String subscription, Boolean sessions, Duration doneRetention) {

    /** How long an SMB source file must be unchanged before it is read, unless stable-for says otherwise. */
    public static final Duration DEFAULT_STABLE_FOR = Duration.ofSeconds(1);

    /** The shortest done-retention: moved files are kept in a folder for each day. */
    public static final Duration MIN_DONE_RETENTION = Duration.ofDays(1);

    /** An endpoint without stable-for, retention and Service Bus settings. */
    public EndpointDefinition(EndpointType type, String queue, String exchange, String routingKey,
            MessageFormat messageFormat, String connection, String directory, String fileName, AfterRead afterRead) {
        this(type, queue, exchange, routingKey, messageFormat, connection, directory, fileName, afterRead, null, null);
    }

    /** An endpoint without Service Bus settings. */
    public EndpointDefinition(EndpointType type, String queue, String exchange, String routingKey,
            MessageFormat messageFormat, String connection, String directory, String fileName, AfterRead afterRead,
            Duration stableFor, Duration retention) {
        this(type, queue, exchange, routingKey, messageFormat, connection, directory, fileName, afterRead,
                stableFor, retention, null, null, null);
    }

    /** An endpoint without done-retention. */
    public EndpointDefinition(EndpointType type, String queue, String exchange, String routingKey,
            MessageFormat messageFormat, String connection, String directory, String fileName, AfterRead afterRead,
            Duration stableFor, Duration retention, String topic, String subscription, Boolean sessions) {
        this(type, queue, exchange, routingKey, messageFormat, connection, directory, fileName, afterRead,
                stableFor, retention, topic, subscription, sessions, null);
    }

    @ConstructorBinding
    public EndpointDefinition {
        if (type == null) {
            throw new IllegalArgumentException("endpoint type is required (ibmmq, rabbitmq, smb or servicebus)");
        }
        switch (type) {
            case IBMMQ -> {
                if (isBlank(queue)) {
                    throw new IllegalArgumentException("ibmmq endpoint requires a queue");
                }
                messageFormat = messageFormat == null ? MessageFormat.MQSTR : messageFormat;
            }
            case RABBITMQ -> {
                if (isBlank(queue) && isBlank(routingKey)) {
                    throw new IllegalArgumentException("rabbitmq endpoint requires a queue or routing-key");
                }
                rejectMessageFormat(messageFormat);
            }
            case SMB -> {
                if (isBlank(connection)) {
                    throw new IllegalArgumentException("smb endpoint requires a connection");
                }
                if (isBlank(directory)) {
                    throw new IllegalArgumentException("smb endpoint requires a directory");
                }
                rejectMessageFormat(messageFormat);
                afterRead = afterRead == null ? AfterRead.MOVE : afterRead;
            }
            case SERVICEBUS -> {
                if (isBlank(connection)) {
                    throw new IllegalArgumentException("servicebus endpoint requires a connection");
                }
                if (isBlank(queue) == isBlank(topic)) {
                    throw new IllegalArgumentException(isBlank(queue)
                            ? "servicebus endpoint requires a queue or a topic"
                            : "servicebus endpoint requires a queue or a topic, not both");
                }
                if (!isBlank(subscription) && isBlank(topic)) {
                    throw new IllegalArgumentException("subscription applies only to servicebus topics");
                }
                rejectMessageFormat(messageFormat);
                sessions = sessions != null && sessions;
            }
        }
        if (type != EndpointType.SERVICEBUS && (topic != null || subscription != null || sessions != null)) {
            throw new IllegalArgumentException("topic, subscription and sessions apply only to servicebus endpoints");
        }
        if (stableFor != null && type != EndpointType.SMB) {
            throw new IllegalArgumentException("stable-for applies only to smb endpoints");
        }
        if (stableFor != null && stableFor.isNegative()) {
            throw new IllegalArgumentException("stable-for must not be negative");
        }
        if (retention != null && (retention.isNegative() || retention.isZero())) {
            throw new IllegalArgumentException("retention must be positive");
        }
        if (doneRetention != null) {
            if (type != EndpointType.SMB) {
                throw new IllegalArgumentException("done-retention applies only to smb sources");
            }
            if (afterRead != AfterRead.MOVE) {
                throw new IllegalArgumentException("done-retention applies only with after-read: move");
            }
            if (doneRetention.compareTo(MIN_DONE_RETENTION) < 0) {
                throw new IllegalArgumentException("done-retention must be at least 1d");
            }
        }
        exchange = exchange == null ? "" : exchange;
    }

    /** The time a source file must be unchanged before it is read. */
    public Duration effectiveStableFor() {
        return stableFor == null ? DEFAULT_STABLE_FOR : stableFor;
    }

    /** Routing key used when publishing to RabbitMQ: the explicit key, otherwise the queue name. */
    public String publishRoutingKey() {
        return isBlank(routingKey) ? queue : routingKey;
    }

    private static void rejectMessageFormat(MessageFormat messageFormat) {
        if (messageFormat != null) {
            throw new IllegalArgumentException("message-format applies only to ibmmq endpoints");
        }
    }

    static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
