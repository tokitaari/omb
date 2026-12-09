package io.github.tokitaari.omb.config;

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
 */
public record EndpointDefinition(
        EndpointType type, String queue, String exchange, String routingKey, MessageFormat messageFormat,
        String connection, String directory, String fileName, AfterRead afterRead) {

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
        exchange = exchange == null ? "" : exchange;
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
