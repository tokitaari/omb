package io.github.tokitaari.omb.config;

import java.time.Duration;

import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * A source, target or dead-letter endpoint of a bridge route.
 *
 * <p>IBM MQ endpoints need a {@code queue}. RabbitMQ endpoints need a {@code queue} (published via
 * the default exchange, consumed directly) or, as a target only, an {@code exchange} with a
 * {@code routing-key}. SMB endpoints need a {@code connection} (see {@link SmbConnection}) and a
 * {@code directory}.
 *
 * @param type       endpoint kind
 * @param queue      queue name
 * @param exchange   RabbitMQ exchange for publishing; empty or absent means the default exchange
 * @param routingKey    RabbitMQ routing key for publishing
 * @param messageFormat IBM MQ only: how messages are written; defaults to {@link MessageFormat#MQSTR}
 * @param connection    SMB only: name of the {@link SmbConnection}
 * @param directory     SMB only: directory within the share
 * @param fileName      SMB target only: Camel Simple expression for the file name; defaults to the
 *                      source file name, otherwise a unique name
 * @param afterRead     SMB source only: what to do with a delivered file; defaults to {@link AfterRead#MOVE}
 * @param stableFor     SMB source only: how long a file must be unchanged before it is read, so files
 *                      still being written are skipped; absent means {@link #DEFAULT_STABLE_FOR}
 * @param retention     dead-letter endpoints only: dead letters older than this are deleted; absent
 *                      means they are kept until someone resends or deletes them
 */
public record EndpointDefinition(
        EndpointType type, String queue, String exchange, String routingKey, MessageFormat messageFormat,
        String connection, String directory, String fileName, AfterRead afterRead, Duration stableFor,
        Duration retention) {

    /** How long an SMB source file must be unchanged before it is read, unless stable-for says otherwise. */
    public static final Duration DEFAULT_STABLE_FOR = Duration.ofSeconds(1);

    /** An endpoint without stable-for and retention. */
    public EndpointDefinition(EndpointType type, String queue, String exchange, String routingKey,
            MessageFormat messageFormat, String connection, String directory, String fileName, AfterRead afterRead) {
        this(type, queue, exchange, routingKey, messageFormat, connection, directory, fileName, afterRead, null, null);
    }

    @ConstructorBinding
    public EndpointDefinition {
        if (type == null) {
            throw new IllegalArgumentException("endpoint type is required (ibmmq, rabbitmq or smb)");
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
