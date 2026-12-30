package io.github.tokitaari.omb.bridge;

import java.nio.charset.StandardCharsets;

import com.azure.core.util.BinaryData;
import io.github.tokitaari.omb.config.BridgeRouteDefinition;
import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.EndpointType;
import io.github.tokitaari.omb.config.NamedConnections;
import io.github.tokitaari.omb.history.MessageEvent;
import io.github.tokitaari.omb.history.MessageHistory;
import org.apache.camel.Exchange;
import org.apache.camel.ExchangePropertyKey;
import org.apache.camel.Message;
import org.apache.camel.support.SynchronizationAdapter;

/**
 * Records in the message history what a route does with each message. It never causes a failure of
 * the route. A failure after the delivery makes the bridge send the message a second time.
 */
final class RouteHistory {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(RouteHistory.class);

    /**
     * Exchange property with the record of the receipt. The later records take the ids from it,
     * because the transform and the send to the target change the headers of the message.
     */
    private static final String RECEIVED_PROPERTY = "ombHistoryReceived";

    /** Exchange property with the record of the result. */
    private static final String RESULT_PROPERTY = "ombHistoryResult";

    /** Exchange property that shows that the target accepted the message. It is missing for a filtered message. */
    private static final String ACCEPTED_PROPERTY = "ombHistoryAccepted";

    /** Exchange property with the id that the source gave to a resent message. */
    static final String RESENT_ID_PROPERTY = "ombHistoryResentId";

    private static final String[] CORRELATION_ID_HEADERS = {"JMSCorrelationID", "CamelSpringRabbitmqCorrelationId",
            "CamelAzureServiceBusCorrelationId"};

    private final BridgeRouteDefinition route;
    private final MessageHistory history;
    private final String source;
    private final String target;
    private final String deadLetter;

    RouteHistory(BridgeRouteDefinition route, MessageHistory history) {
        this.route = route;
        this.history = history;
        this.source = DeadLetterDetails.describe(route.source());
        this.target = describeTarget(route.target());
        this.deadLetter = route.deadLetter() == null ? null : describeTarget(route.deadLetter());
    }

    /**
     * The route read a message. The record with the result follows at the end of the exchange, see
     * {@link #writeResult}.
     */
    void received(Exchange exchange) {
        safely(() -> {
            MessageEvent event = new MessageEvent(history.now(), exchange.getExchangeId(), route.id(),
                    MessageEvent.Type.RECEIVED, SourceMessageIds.fullId(exchange), null, correlationId(exchange),
                    source, null, size(exchange), null, null, null, null);
            exchange.setProperty(RECEIVED_PROPERTY, event);
            // Camel starts the last added completion first. This one comes before the duplicate check and
            // after the consumer. Thus it runs when the id is stored and before the source is acknowledged.
            exchange.getExchangeExtension().addOnCompletion(new SynchronizationAdapter() {
                @Override
                public void onComplete(Exchange done) {
                    writeResult(done);
                }
            });
            history.record(event);
        });
    }

    /** The target accepted the message. {@link #finished} makes the record. */
    void accepted(Exchange exchange) {
        exchange.setProperty(ACCEPTED_PROPERTY, true);
    }

    /** The route is done with a message, and there was no failure. */
    void finished(Exchange exchange) {
        safely(() -> {
            if (Boolean.TRUE.equals(exchange.getProperty(ExchangePropertyKey.DUPLICATE_MESSAGE, Boolean.class))) {
                result(exchange, MessageEvent.Type.DUPLICATE, null, null, null, null, null);
            } else if (exchange.getProperty(ACCEPTED_PROPERTY) == null) {
                result(exchange, MessageEvent.Type.FILTERED, null, null, null, null, null);
            } else {
                result(exchange, MessageEvent.Type.DELIVERED, target, targetMessageId(exchange, route.target()),
                        attempts(exchange), null, null);
            }
        });
    }

    /** The dead-letter endpoint accepted the message. */
    void deadLettered(Exchange exchange) {
        safely(() -> {
            // A file on an SMB share has no headers, so its name is the id for the resend and the deletion.
            String id = exchange.getMessage().getHeader(route.deadLetter().type() == EndpointType.SMB
                    ? Exchange.FILE_NAME : DeadLetterDetails.ID, String.class);
            result(exchange, MessageEvent.Type.DEAD_LETTERED, deadLetter, null, attempts(exchange),
                    errorType(exchange.getProperty(Exchange.EXCEPTION_CAUGHT, Throwable.class)), id);
        });
    }

    /**
     * Writes the result after the bridge stored the id for the duplicate check. A write before that
     * makes the time longer in which a crash causes a duplicate.
     */
    private void writeResult(Exchange exchange) {
        safely(() -> {
            MessageEvent result = exchange.getProperty(RESULT_PROPERTY, MessageEvent.class);
            if (result != null) {
                history.record(result);
            }
        });
    }

    /** The source accepted a resent dead letter. Keeps the new id for the record of the resend. */
    void resent(Exchange exchange) {
        safely(() -> exchange.setProperty(RESENT_ID_PROPERTY, targetMessageId(exchange, route.source())));
    }

    /** Keeps the record of the result, with the current time, until {@link #writeResult}. */
    private void result(Exchange exchange, MessageEvent.Type type, String to, String targetMessageId, Integer attempts,
            String error, String deadLetterId) {
        MessageEvent received = exchange.getProperty(RECEIVED_PROPERTY, MessageEvent.class);
        if (received == null) {
            LOG.error("Route {}: no record of the receipt for the history record '{}'", route.id(), type.value());
            return;
        }
        exchange.setProperty(RESULT_PROPERTY, new MessageEvent(history.now(), received.processingId(), route.id(), type, received.messageId(),
                targetMessageId, received.correlationId(), source, to, received.sizeBytes(), attempts, error,
                deadLetterId, null));
    }

    private void safely(Runnable work) {
        try {
            work.run();
        } catch (RuntimeException e) {
            LOG.error("Route {}: cannot make the record for the message history. The delivery continues", route.id(), e);
        }
    }

    private static Integer attempts(Exchange exchange) {
        return exchange.getProperty(DeadLetterDetails.ATTEMPTS_PROPERTY, 1, Integer.class);
    }

    /**
     * The id that the message has at the endpoint after the send. RabbitMQ and Service Bus get the
     * key of the source message. IBM MQ gives a new id, which Camel puts into the header.
     */
    private static String targetMessageId(Exchange exchange, EndpointDefinition endpoint) {
        return switch (endpoint.type()) {
            case IBMMQ -> exchange.getMessage().getHeader("JMSMessageID", String.class);
            case RABBITMQ, SERVICEBUS -> SourceMessageIds.key(exchange);
            case SMB -> exchange.getMessage().getHeader(Exchange.FILE_NAME, String.class);
        };
    }

    /** The target as in {@link DeadLetterDetails#describe}, for RabbitMQ also with exchange and routing key. */
    static String describeTarget(EndpointDefinition endpoint) {
        if (endpoint.type() != EndpointType.RABBITMQ || endpoint.exchange() == null
                || endpoint.exchange().isBlank()) {
            return DeadLetterDetails.describe(endpoint);
        }
        return "rabbitmq:" + (NamedConnections.usesDefault(endpoint) ? "" : NamedConnections.nameOf(endpoint) + ":")
                + endpoint.exchange() + "/" + endpoint.publishRoutingKey();
    }

    /** The class of the failure and of its first cause. The text is not included, because it can contain message content. */
    static String errorType(Throwable failure) {
        if (failure == null) {
            return null;
        }
        Throwable root = failure;
        for (int depth = 0; root.getCause() != null && depth < 20; depth++) {
            root = root.getCause();
        }
        String type = failure.getClass().getSimpleName();
        return root == failure ? type : type + " (" + root.getClass().getSimpleName() + ")";
    }

    private static String correlationId(Exchange exchange) {
        for (String header : CORRELATION_ID_HEADERS) {
            String id = exchange.getMessage().getHeader(header, String.class);
            if (id != null && !id.isBlank()) {
                return id;
            }
        }
        return null;
    }

    /** The size of the source message without a conversion of the body. */
    private static Long size(Exchange exchange) {
        Message message = exchange.getMessage();
        Long fileLength = message.getHeader(Exchange.FILE_LENGTH, Long.class);
        if (fileLength != null) {
            return fileLength;
        }
        Object body = message.getBody();
        if (body instanceof byte[] bytes) {
            return (long) bytes.length;
        }
        if (body instanceof String text) {
            return (long) text.getBytes(StandardCharsets.UTF_8).length;
        }
        if (body instanceof BinaryData data) {
            return data.getLength();
        }
        return null;
    }
}
