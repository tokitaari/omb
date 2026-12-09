package io.github.tokitaari.omb.support;

import java.util.ArrayList;
import java.util.List;

import com.ibm.mq.jakarta.jms.MQConnectionFactory;
import com.ibm.msg.client.jakarta.wmq.WMQConstants;
import jakarta.jms.JMSException;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.QueueBuilder;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitAdmin;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.jms.core.JmsTemplate;

/**
 * Test-side access to the brokers, independent of the bridge under test, so tests observe the
 * bridge only from the outside.
 */
public final class BrokerClient implements AutoCloseable {

    private final JmsTemplate jms;
    private final CachingConnectionFactory rabbitConnections;
    private final RabbitTemplate rabbit;
    private final RabbitAdmin rabbitAdmin;

    public BrokerClient() {
        try {
            MQConnectionFactory factory = new MQConnectionFactory();
            factory.setTransportType(WMQConstants.WMQ_CM_CLIENT);
            factory.setQueueManager("QM1");
            factory.setChannel("DEV.APP.SVRCONN");
            factory.setConnectionNameList(TestInfrastructure.IBM_MQ.getHost() + "("
                    + TestInfrastructure.IBM_MQ.getMappedPort(1414) + ")");
            factory.setBooleanProperty(WMQConstants.USER_AUTHENTICATION_MQCSP, true);
            factory.setStringProperty(WMQConstants.USERID, "app");
            factory.setStringProperty(WMQConstants.PASSWORD, TestInfrastructure.MQ_APP_PASSWORD);
            jms = new JmsTemplate(factory);
            jms.setReceiveTimeout(500);
        } catch (JMSException e) {
            throw new IllegalStateException(e);
        }
        rabbitConnections = new CachingConnectionFactory(TestInfrastructure.RABBITMQ.getHost(),
                TestInfrastructure.RABBITMQ.getAmqpPort());
        rabbitConnections.setUsername(TestInfrastructure.RABBITMQ.getAdminUsername());
        rabbitConnections.setPassword(TestInfrastructure.RABBITMQ.getAdminPassword());
        rabbit = new RabbitTemplate(rabbitConnections);
        rabbitAdmin = new RabbitAdmin(rabbitConnections);
    }

    public void putToMq(String queue, String body) {
        jms.convertAndSend(queue, body);
    }

    /** Receives up to {@code count} messages, waiting at most {@code timeoutMillis} in total. */
    public List<String> receiveFromMq(String queue, int count, long timeoutMillis) {
        List<String> received = new ArrayList<>();
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (received.size() < count && System.currentTimeMillis() < deadline) {
            Object body = jms.receiveAndConvert(queue);
            if (body instanceof byte[] bytes) {
                received.add(new String(bytes, java.nio.charset.StandardCharsets.UTF_8));
            } else if (body != null) {
                received.add((String) body);
            }
        }
        return received;
    }

    /** A message as IBM MQ stored it: MQMD format plus text body. */
    public record RawMqMessage(String mqmdFormat, String body) {
    }

    /**
     * Receives one message and reports its MQMD format, which shows whether the sender added a JMS
     * RFH2 header ({@code MQHRF2}) or wrote a plain string ({@code MQSTR}).
     */
    public RawMqMessage receiveRawFromMq(String queue, long timeoutMillis) {
        return jms.execute(session -> {
            com.ibm.mq.jakarta.jms.MQQueue destination = new com.ibm.mq.jakarta.jms.MQQueue(queue);
            destination.setBooleanProperty(WMQConstants.WMQ_MQMD_READ_ENABLED, true);
            try (jakarta.jms.MessageConsumer consumer = session.createConsumer(destination)) {
                jakarta.jms.Message message = consumer.receive(timeoutMillis);
                if (message == null) {
                    return null;
                }
                String body = message instanceof jakarta.jms.TextMessage text
                        ? text.getText()
                        : new String(message.getBody(byte[].class), java.nio.charset.StandardCharsets.UTF_8);
                return new RawMqMessage(message.getStringProperty("JMS_IBM_MQMD_Format").trim(), body);
            }
        }, true);
    }

    /** Publishes raw bytes without content type, as many non-Java producers do. */
    public void publishBytesToRabbit(String queue, String body, String messageId) {
        org.springframework.amqp.core.MessageProperties properties = new org.springframework.amqp.core.MessageProperties();
        properties.setContentType(null);
        if (messageId != null) {
            properties.setMessageId(messageId);
        }
        rabbit.send("", queue, new Message(body.getBytes(java.nio.charset.StandardCharsets.UTF_8), properties));
    }

    public void drainMq(String queue) {
        while (jms.receiveAndConvert(queue) != null) {
            // discard leftovers
        }
    }

    public void declareRabbitQueue(String queue) {
        rabbitAdmin.declareQueue(QueueBuilder.durable(queue).build());
    }

    public void deleteRabbitQueue(String queue) {
        rabbitAdmin.deleteQueue(queue);
    }

    public void publishToRabbit(String queue, String body) {
        rabbit.convertAndSend("", queue, body);
    }

    /** Receives up to {@code count} messages, waiting at most {@code timeoutMillis} in total. */
    public List<String> receiveFromRabbit(String queue, int count, long timeoutMillis) {
        List<String> received = new ArrayList<>();
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (received.size() < count && System.currentTimeMillis() < deadline) {
            Message message = rabbit.receive(queue, 200);
            if (message != null) {
                received.add(new String(message.getBody(), java.nio.charset.StandardCharsets.UTF_8));
            }
        }
        return received;
    }

    @Override
    public void close() {
        rabbitConnections.destroy();
    }
}
