package io.github.tokitaari.omb.bridge;

import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import org.apache.camel.Exchange;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;
import org.springframework.amqp.core.MessageProperties;
import org.springframework.amqp.rabbit.connection.CorrelationData;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

/**
 * Publishes to RabbitMQ. It returns only after the broker confirmed that it routed the message to
 * one or more queues and persisted it.
 *
 * <p>Uses publisher confirms and the {@code mandatory} flag. Without them, RabbitMQ accepts messages
 * that match no queue and drops them without a warning. Each failure causes an exception, so the
 * route retries and does not acknowledge the source message.
 */
public class ReliableRabbitSender {

    /** Header carrying the id of the message at its source, for downstream duplicate detection. */
    public static final String SOURCE_MESSAGE_ID = "omb-source-message-id";

    private final RabbitTemplate template;
    private final Duration confirmTimeout;

    public ReliableRabbitSender(RabbitTemplate template, Duration confirmTimeout) {
        if (!template.isMandatoryFor(null)) {
            throw new IllegalArgumentException("RabbitTemplate must publish with mandatory=true");
        }
        this.template = template;
        this.confirmTimeout = confirmTimeout;
    }

    /** Publishes the body of the exchange and waits for the confirm of the broker. Causes an exception if the broker did not route or persist the message. */
    public void send(Exchange exchange, String rabbitExchange, String routingKey) throws Exception {
        Message message = toAmqpMessage(exchange);
        CorrelationData correlation = new CorrelationData(UUID.randomUUID().toString());
        template.send(rabbitExchange, routingKey, message, correlation);

        CorrelationData.Confirm confirm;
        try {
            confirm = correlation.getFuture().get(confirmTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new RabbitDeliveryException("no publisher confirm within " + confirmTimeout, e);
        } catch (ExecutionException e) {
            throw new RabbitDeliveryException("publisher confirm failed", e.getCause());
        }
        if (!confirm.ack()) {
            throw new RabbitDeliveryException("broker rejected message: " + confirm.reason(), null);
        }
        if (correlation.getReturned() != null) {
            throw new RabbitDeliveryException("message was unroutable (exchange '" + rabbitExchange
                    + "', routing key '" + routingKey + "'): " + correlation.getReturned().getReplyText(), null);
        }
    }

    /**
     * Makes the AMQP message. Its message id is the key of the source message. A copy after a broken
     * link thus has the same id, and the duplicate check of the next route drops it.
     */
    static Message toAmqpMessage(Exchange exchange) {
        org.apache.camel.Message in = exchange.getMessage();
        Object body = in.getBody();
        MessageProperties properties = new MessageProperties();
        properties.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
        properties.setContentType(body instanceof String
                ? MessageProperties.CONTENT_TYPE_TEXT_PLAIN : MessageProperties.CONTENT_TYPE_BYTES);
        String sourceId = SourceMessageIds.key(exchange);
        properties.setMessageId(sourceId);
        properties.setHeader(SOURCE_MESSAGE_ID, sourceId);
        // Failure details of dead-lettered messages travel as AMQP headers.
        in.getHeaders().forEach((name, value) -> {
            if (name.startsWith(DeadLetterDetails.PREFIX) && value != null) {
                properties.setHeader(name, value.toString());
            }
        });
        byte[] bytes = body == null ? new byte[0] : in.getBody(byte[].class);
        return new Message(bytes, properties);
    }

    /** Thrown when RabbitMQ did not take responsibility for a message. */
    public static class RabbitDeliveryException extends Exception {
        public RabbitDeliveryException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
