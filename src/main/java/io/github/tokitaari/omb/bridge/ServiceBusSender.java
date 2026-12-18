package io.github.tokitaari.omb.bridge;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import com.azure.identity.DefaultAzureCredentialBuilder;
import com.azure.messaging.servicebus.ServiceBusClientBuilder;
import com.azure.messaging.servicebus.ServiceBusMessage;
import com.azure.messaging.servicebus.ServiceBusSenderClient;
import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.ServiceBusConnection;
import org.apache.camel.Exchange;

/**
 * Sends to an Azure Service Bus queue or topic. It returns only after Service Bus accepted the
 * message. Each failure causes an exception, so the route retries and does not acknowledge the
 * source message.
 *
 * <p>Each message gets the id that it had at its source as {@code MessageId}. Thus a queue or topic
 * with duplicate detection drops a message that the bridge sends a second time. This can occur
 * after a crash between the send and the acknowledgement of the source.
 *
 * <p>The class creates senders at the first use and keeps one for each namespace and entity. They
 * share one AMQP connection for each namespace.
 */
public class ServiceBusSender implements AutoCloseable {

    /** Application property carrying the id of the message at its source. */
    public static final String SOURCE_MESSAGE_ID = ReliableRabbitSender.SOURCE_MESSAGE_ID;

    /** Camel header with the session id of a message received from Service Bus. */
    static final String SESSION_ID_HEADER = "CamelAzureServiceBusSessionId";

    private record Key(ServiceBusConnection connection, String entity) {
    }

    private final Map<ServiceBusConnection, ServiceBusClientBuilder> builders = new ConcurrentHashMap<>();
    private final Map<Key, ServiceBusSenderClient> senders = new ConcurrentHashMap<>();

    /**
     * Sends the exchange's message.
     *
     * @param messageId the id the message had at its source, used as {@code MessageId}
     * @param routeId   the route, used as session id when the target requires sessions and the
     *                  message did not come with one
     */
    public void send(Exchange exchange, ServiceBusConnection connection, EndpointDefinition target,
            String messageId, String routeId) {
        String entity = target.queue() != null ? target.queue() : target.topic();
        ServiceBusSenderClient sender = senders.computeIfAbsent(new Key(connection, entity), key -> {
            ServiceBusClientBuilder.ServiceBusSenderClientBuilder builder = builder(connection).sender();
            return (target.queue() != null ? builder.queueName(entity) : builder.topicName(entity)).buildClient();
        });
        sender.sendMessage(toServiceBusMessage(exchange, target, messageId, routeId));
    }

    static ServiceBusMessage toServiceBusMessage(Exchange exchange, EndpointDefinition target, String messageId,
            String routeId) {
        org.apache.camel.Message in = exchange.getMessage();
        Object body = in.getBody();
        byte[] bytes = body == null ? new byte[0] : in.getBody(byte[].class);
        ServiceBusMessage message = new ServiceBusMessage(bytes);
        message.setContentType(body instanceof String ? "text/plain" : "application/octet-stream");
        message.setMessageId(messageId);
        if (Boolean.TRUE.equals(target.sessions())) {
            // Messages of one session are delivered in order; without an incoming session the route is one session.
            String session = in.getHeader(SESSION_ID_HEADER, String.class);
            message.setSessionId(session != null && !session.isEmpty() ? session : routeId);
        }
        String sourceId = sourceSystemId(in);
        if (sourceId != null) {
            message.getApplicationProperties().put(SOURCE_MESSAGE_ID, sourceId);
        }
        // Failure details of dead-lettered messages travel as application properties.
        in.getHeaders().forEach((name, value) -> {
            if (name.startsWith(DeadLetterDetails.PREFIX) && value != null) {
                message.getApplicationProperties().put(name, value.toString());
            }
        });
        return message;
    }

    private static String sourceSystemId(org.apache.camel.Message in) {
        for (String header : new String[] {"JMSMessageID", "CamelSpringRabbitmqMessageId", "CamelAzureServiceBusMessageId"}) {
            String id = in.getHeader(header, String.class);
            if (id != null) {
                return id;
            }
        }
        return null;
    }

    private ServiceBusClientBuilder builder(ServiceBusConnection connection) {
        return builders.computeIfAbsent(connection, ServiceBusSender::newBuilder);
    }

    /** A client builder that signs in with the connection string, or with Microsoft Entra ID. */
    public static ServiceBusClientBuilder newBuilder(ServiceBusConnection connection) {
        ServiceBusClientBuilder builder = new ServiceBusClientBuilder();
        if (connection.usesEntraId()) {
            return builder.credential(connection.namespace(), new DefaultAzureCredentialBuilder().build());
        }
        return builder.connectionString(connection.connectionString());
    }

    @Override
    public void close() {
        senders.values().forEach(ServiceBusSenderClient::close);
        senders.clear();
        builders.clear();
    }
}
