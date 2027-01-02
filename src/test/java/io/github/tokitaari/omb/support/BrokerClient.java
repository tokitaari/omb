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
    private final org.springframework.jms.connection.CachingConnectionFactory jmsConnections;
    private final CachingConnectionFactory rabbitConnections;
    private final RabbitTemplate rabbit;
    private final RabbitAdmin rabbitAdmin;

    public BrokerClient() {
        this("QM1", TestInfrastructure.IBM_MQ, TestInfrastructure.RABBITMQ);
    }

    /** A client for another queue manager and RabbitMQ broker, for example those of {@link SecondBrokers}. */
    public BrokerClient(String queueManager, org.testcontainers.containers.GenericContainer<?> ibmMq,
            org.testcontainers.rabbitmq.RabbitMQContainer rabbitMq) {
        try {
            MQConnectionFactory factory = new MQConnectionFactory();
            factory.setTransportType(WMQConstants.WMQ_CM_CLIENT);
            factory.setQueueManager(queueManager);
            factory.setChannel("DEV.APP.SVRCONN");
            factory.setConnectionNameList(ibmMq.getHost() + "(" + ibmMq.getMappedPort(1414) + ")");
            factory.setBooleanProperty(WMQConstants.USER_AUTHENTICATION_MQCSP, true);
            factory.setStringProperty(WMQConstants.USERID, "app");
            factory.setStringProperty(WMQConstants.PASSWORD, TestInfrastructure.MQ_APP_PASSWORD);
            // One cached connection, like the bridge itself, instead of a new connection per operation.
            jmsConnections = new org.springframework.jms.connection.CachingConnectionFactory(factory);
            jms = new JmsTemplate(jmsConnections);
            jms.setReceiveTimeout(500);
        } catch (JMSException e) {
            throw new IllegalStateException(e);
        }
        rabbitConnections = new CachingConnectionFactory(rabbitMq.getHost(), rabbitMq.getAmqpPort());
        rabbitConnections.setUsername(rabbitMq.getAdminUsername());
        rabbitConnections.setPassword(rabbitMq.getAdminPassword());
        rabbit = new RabbitTemplate(rabbitConnections);
        rabbitAdmin = new RabbitAdmin(rabbitConnections);
    }

    public void putToMq(String queue, String body) {
        jms.convertAndSend(queue, body);
    }

    /** Puts a JMS text message with these string properties. */
    public void putToMqWithProperties(String queue, String body, java.util.Map<String, String> properties) {
        jms.convertAndSend(queue, body, message -> {
            for (var property : properties.entrySet()) {
                message.setStringProperty(property.getKey(), property.getValue());
            }
            return message;
        });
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

    /** Publishes a message without message id, but with the source message id header of the bridge. */
    public void publishBytesToRabbitWithSourceId(String queue, String body, String sourceId) {
        org.springframework.amqp.core.MessageProperties properties = new org.springframework.amqp.core.MessageProperties();
        properties.setContentType(null);
        properties.setHeader(io.github.tokitaari.omb.bridge.ReliableRabbitSender.SOURCE_MESSAGE_ID, sourceId);
        rabbit.send("", queue, new Message(body.getBytes(java.nio.charset.StandardCharsets.UTF_8), properties));
    }

    /** Writes a file to the test SMB share, creating the directory if needed. */
    public void writeSmbFile(String directory, String name, String content) {
        writeSmbFile(directory, name, content.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    /** Writes a file with these bytes to the test SMB share, creating the directory if needed. */
    public void writeSmbFile(String directory, String name, byte[] content) {
        withShare(share -> {
            if (!share.folderExists(directory)) {
                share.mkdir(directory);
            }
            try (com.hierynomus.smbj.share.File file = share.openFile(directory + "\\" + name,
                    java.util.EnumSet.of(com.hierynomus.msdtyp.AccessMask.GENERIC_WRITE), null,
                    com.hierynomus.mssmb2.SMB2ShareAccess.ALL,
                    com.hierynomus.mssmb2.SMB2CreateDisposition.FILE_OVERWRITE_IF, null)) {
                file.write(content, 0);
            }
            return null;
        });
    }

    /** Writes a file with this last-write time, creating the directories if needed. */
    public void writeSmbFile(String directory, String name, String content, java.time.Instant modified) {
        withShare(share -> {
            String path = "";
            for (String part : directory.split("[/\\\\]")) {
                path = path.isEmpty() ? part : path + "\\" + part;
                if (!share.folderExists(path)) {
                    share.mkdir(path);
                }
            }
            try (com.hierynomus.smbj.share.File file = share.openFile(path + "\\" + name,
                    java.util.EnumSet.of(com.hierynomus.msdtyp.AccessMask.GENERIC_WRITE,
                            com.hierynomus.msdtyp.AccessMask.FILE_WRITE_ATTRIBUTES), null,
                    com.hierynomus.mssmb2.SMB2ShareAccess.ALL,
                    com.hierynomus.mssmb2.SMB2CreateDisposition.FILE_OVERWRITE_IF, null)) {
                file.write(content.getBytes(java.nio.charset.StandardCharsets.UTF_8), 0);
                com.hierynomus.msdtyp.FileTime time = com.hierynomus.msdtyp.FileTime.ofEpochMillis(modified.toEpochMilli());
                file.setFileInformation(new com.hierynomus.msfscc.fileinformation.FileBasicInformation(
                        time, time, time, time, com.hierynomus.msfscc.FileAttributes.FILE_ATTRIBUTE_NORMAL.getValue()));
            }
            return null;
        });
    }

    /**
     * Lists a directory. Samba can close the directory handle while the bridge creates the
     * directory or renames a file in it (STATUS_FILE_CLOSED). The test then lists again.
     */
    private static List<com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation> listWithRetry(
            com.hierynomus.smbj.share.DiskShare share, String directory) {
        for (int attempt = 1; ; attempt++) {
            try {
                return share.list(directory);
            } catch (com.hierynomus.mssmb2.SMBApiException e) {
                if (attempt == 3 || e.getStatus() != com.hierynomus.mserref.NtStatus.STATUS_FILE_CLOSED) {
                    throw e;
                }
            }
        }
    }

    /** Names of the subdirectories of a directory of the test SMB share, sorted, without . and ... */
    public List<String> listSmbFolders(String directory) {
        return withShare(share -> {
            if (!share.folderExists(directory)) {
                return List.<String>of();
            }
            return listWithRetry(share, directory).stream()
                    .filter(f -> (f.getFileAttributes()
                            & com.hierynomus.msfscc.FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue()) != 0)
                    .map(com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation::getFileName)
                    .filter(n -> !n.equals(".") && !n.equals(".."))
                    .sorted()
                    .toList();
        });
    }

    /** Names of regular files in a directory of the test SMB share, sorted; empty if it does not exist. */
    public List<String> listSmbFiles(String directory) {
        return withShare(share -> {
            if (!share.folderExists(directory)) {
                return List.<String>of();
            }
            return listWithRetry(share, directory).stream()
                    .filter(f -> (f.getFileAttributes()
                            & com.hierynomus.msfscc.FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue()) == 0)
                    .map(com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation::getFileName)
                    .sorted()
                    .toList();
        });
    }

    /**
     * Lists the moved files of an SMB source as paths {@code <day>/<hour>/<name>}, below
     * {@code <directory>/.done}.
     */
    public List<String> listDoneFiles(String directory) {
        List<String> paths = new ArrayList<>();
        for (String day : listSmbFolders(directory + "/.done")) {
            for (String hour : listSmbFolders(directory + "/.done/" + day)) {
                for (String name : listSmbFiles(directory + "/.done/" + day + "/" + hour)) {
                    paths.add(day + "/" + hour + "/" + name);
                }
            }
        }
        return paths;
    }

    public String readSmbFile(String directory, String name) {
        return withShare(share -> {
            try (com.hierynomus.smbj.share.File file = share.openFile(directory + "\\" + name,
                    java.util.EnumSet.of(com.hierynomus.msdtyp.AccessMask.GENERIC_READ), null,
                    com.hierynomus.mssmb2.SMB2ShareAccess.ALL,
                    com.hierynomus.mssmb2.SMB2CreateDisposition.FILE_OPEN, null);
                    java.io.InputStream in = file.getInputStream()) {
                return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        });
    }

    private <T> T withShare(java.util.function.Function<com.hierynomus.smbj.share.DiskShare, T> action) {
        try (com.hierynomus.smbj.SMBClient client = new com.hierynomus.smbj.SMBClient();
                com.hierynomus.smbj.connection.Connection connection = client.connect(
                        TestInfrastructure.SAMBA.getHost(), TestInfrastructure.SAMBA.getMappedPort(445))) {
            com.hierynomus.smbj.session.Session session = connection.authenticate(
                    new com.hierynomus.smbj.auth.AuthenticationContext(TestInfrastructure.SMB_USER,
                            TestInfrastructure.SMB_PASSWORD.toCharArray(), null));
            try (com.hierynomus.smbj.share.DiskShare share =
                    (com.hierynomus.smbj.share.DiskShare) session.connectShare(TestInfrastructure.SMB_SHARE)) {
                return action.apply(share);
            }
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    public void drainMq(String queue) {
        while (jms.receiveAndConvert(queue) != null) {
            // discard leftovers
        }
    }

    public void declareRabbitQueue(String queue) {
        rabbitAdmin.declareQueue(QueueBuilder.durable(queue).build());
    }

    /** The number of ready messages in the queue. Works while the bridge consumes the queue as an exclusive consumer. */
    public long rabbitMessageCount(String queue) {
        java.util.Properties info = rabbitAdmin.getQueueProperties(queue);
        return info == null ? 0 : ((Number) info.get(org.springframework.amqp.rabbit.core.RabbitAdmin.QUEUE_MESSAGE_COUNT)).longValue();
    }

    public void deleteRabbitQueue(String queue) {
        rabbitAdmin.deleteQueue(queue);
    }

    public void publishToRabbit(String queue, String body) {
        rabbit.convertAndSend("", queue, body);
    }

    /** Publishes a text message with these headers, for example a dead letter of a route that does not exist now. */
    public void publishToRabbitWithHeaders(String queue, String body, java.util.Map<String, Object> headers) {
        rabbit.convertAndSend("", queue, body, message -> {
            message.getMessageProperties().getHeaders().putAll(headers);
            return message;
        });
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

    /** Receives the unchanged body of one RabbitMQ message, or {@code null} after {@code timeoutMillis}. */
    public byte[] receiveBytesFromRabbit(String queue, long timeoutMillis) {
        Message message = rabbit.receive(queue, timeoutMillis);
        return message == null ? null : message.getBody();
    }

    /** A received message with its body and its application headers or JMS properties. */
    public record ReceivedMessage(String body, java.util.Map<String, Object> headers) {
    }

    /** Receives one RabbitMQ message with its headers, or {@code null} after {@code timeoutMillis}. */
    public ReceivedMessage receiveFromRabbitWithHeaders(String queue, long timeoutMillis) {
        Message message = rabbit.receive(queue, timeoutMillis);
        if (message == null) {
            return null;
        }
        return new ReceivedMessage(new String(message.getBody(), java.nio.charset.StandardCharsets.UTF_8),
                new java.util.HashMap<>(message.getMessageProperties().getHeaders()));
    }

    /** Receives one IBM MQ message with its JMS properties, or {@code null} after {@code timeoutMillis}. */
    public ReceivedMessage receiveFromMqWithProperties(String queue, long timeoutMillis) {
        long previous = jms.getReceiveTimeout();
        jms.setReceiveTimeout(timeoutMillis);
        try {
            jakarta.jms.Message message = jms.receive(queue);
            if (message == null) {
                return null;
            }
            java.util.Map<String, Object> properties = new java.util.HashMap<>();
            for (Object name : java.util.Collections.list(message.getPropertyNames())) {
                properties.put((String) name, message.getObjectProperty((String) name));
            }
            String body = message instanceof jakarta.jms.TextMessage text
                    ? text.getText()
                    : new String(message.getBody(byte[].class), java.nio.charset.StandardCharsets.UTF_8);
            return new ReceivedMessage(body, properties);
        } catch (JMSException e) {
            throw new IllegalStateException(e);
        } finally {
            jms.setReceiveTimeout(previous);
        }
    }

    @Override
    public void close() {
        rabbitConnections.destroy();
        jmsConnections.destroy();
    }
}
