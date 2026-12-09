package io.github.tokitaari.omb.deadletter;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import io.github.tokitaari.omb.bridge.DeadLetterDetails;
import jakarta.jms.BytesMessage;
import jakarta.jms.Connection;
import jakarta.jms.ConnectionFactory;
import jakarta.jms.JMSException;
import jakarta.jms.Message;
import jakarta.jms.MessageConsumer;
import jakarta.jms.QueueBrowser;
import jakarta.jms.Session;
import jakarta.jms.TextMessage;

/** Dead letters in an IBM MQ queue; taking a message is a local transaction. */
class IbmMqDeadLetterStore implements DeadLetterStore {

    private final ConnectionFactory connectionFactory;
    private final String queue;

    IbmMqDeadLetterStore(ConnectionFactory connectionFactory, String queue) {
        this.connectionFactory = connectionFactory;
        this.queue = queue;
    }

    @Override
    public List<DeadLetter> list(int limit) {
        try (Connection connection = connectionFactory.createConnection()) {
            connection.start();
            try (Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE);
                    QueueBrowser browser = session.createBrowser(session.createQueue(queue))) {
                List<DeadLetter> result = new ArrayList<>();
                Enumeration<?> messages = browser.getEnumeration();
                while (messages.hasMoreElements() && result.size() < limit) {
                    result.add(toDeadLetter((Message) messages.nextElement()));
                }
                return result;
            }
        } catch (JMSException e) {
            throw new IllegalStateException("cannot browse IBM MQ queue " + queue, e);
        }
    }

    @Override
    public boolean take(String id, Action action) throws Exception {
        DeadLetterStore.checkId(id);
        String selector = id.startsWith("ID:")
                ? "JMSMessageID = '" + id + "'"
                : DeadLetterDetails.ID + " = '" + id + "'";
        try (Connection connection = connectionFactory.createConnection()) {
            connection.start();
            try (Session session = connection.createSession(true, Session.SESSION_TRANSACTED);
                    MessageConsumer consumer = session.createConsumer(session.createQueue(queue), selector)) {
                Message message = consumer.receive(2_000);
                if (message == null) {
                    return false;
                }
                try {
                    action.accept(toDeadLetter(message));
                    session.commit();
                    return true;
                } catch (Exception e) {
                    session.rollback();
                    throw e;
                }
            }
        }
    }

    private static DeadLetter toDeadLetter(Message message) throws JMSException {
        Map<String, String> headers = new HashMap<>();
        for (Object name : Collections.list(message.getPropertyNames())) {
            String key = (String) name;
            if (!key.startsWith("JMS")) {
                Object value = message.getObjectProperty(key);
                if (value != null) {
                    headers.put(key, value.toString());
                }
            }
        }
        String id = headers.getOrDefault(DeadLetterDetails.ID, message.getJMSMessageID());
        java.time.Instant parkedAt = DeadLetter.parkedAt(headers,
                message.getJMSTimestamp() > 0 ? java.time.Instant.ofEpochMilli(message.getJMSTimestamp()) : null);
        if (message instanceof TextMessage text) {
            String body = text.getText();
            return new DeadLetter(id, body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8), true, headers, parkedAt);
        }
        if (message instanceof BytesMessage bytes) {
            byte[] body = new byte[(int) bytes.getBodyLength()];
            bytes.readBytes(body);
            bytes.reset();
            return new DeadLetter(id, body, false, headers, parkedAt);
        }
        byte[] body = message.getBody(byte[].class);
        return new DeadLetter(id, body == null ? new byte[0] : body, false, headers, parkedAt);
    }
}
