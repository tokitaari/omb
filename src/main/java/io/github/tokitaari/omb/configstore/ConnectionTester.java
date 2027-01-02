package io.github.tokitaari.omb.configstore;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.Share;
import com.rabbitmq.client.Channel;
import com.azure.core.amqp.AmqpRetryOptions;
import com.azure.core.amqp.exception.AmqpErrorCondition;
import com.azure.core.amqp.exception.AmqpException;
import com.azure.messaging.servicebus.ServiceBusClientBuilder;
import com.azure.messaging.servicebus.ServiceBusReceiverClient;
import com.azure.messaging.servicebus.ServiceBusSenderClient;
import com.azure.messaging.servicebus.ServiceBusSessionReceiverClient;
import io.github.tokitaari.omb.bridge.MessagingConnections;
import io.github.tokitaari.omb.bridge.ServiceBusSender;
import io.github.tokitaari.omb.config.NamedConnections;
import io.github.tokitaari.omb.config.BridgeRouteDefinition;
import io.github.tokitaari.omb.config.ServiceBusConnection;
import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.EndpointType;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.config.SmbConnection;
import io.github.tokitaari.omb.files.FileShare;
import io.github.tokitaari.omb.tls.TlsErrors;
import io.github.tokitaari.omb.ui.RouteOverview;
import jakarta.jms.JMSException;
import jakarta.jms.QueueBrowser;
import jakarta.jms.Session;

/**
 * Before the bridge applies a configuration, this class checks the queues, exchanges, SMB shares,
 * SFTP servers and Service Bus entities of each route. They must exist, and the configured credentials must
 * reach them. The class sends and receives nothing:
 * <ul>
 *   <li>It declares RabbitMQ queues and exchanges passively.</li>
 *   <li>It opens IBM MQ source queues for browsing, and other IBM MQ queues for putting.</li>
 *   <li>It connects to SMB shares and SFTP servers.</li>
 *   <li>It peeks Service Bus sources, and opens Service Bus targets for sending.</li>
 * </ul>
 * It explains TLS failures of RabbitMQ and IBM MQ connections in plain words ({@link TlsErrors}).
 */
public class ConnectionTester {

    /** The result for one endpoint of one route. */
    public record Check(String route, String role, String endpoint, boolean ok, String detail) {
    }

    private final MessagingConnections connections;
    private final SmbConfig smbConfig = SmbConfig.builder().withTimeout(5, TimeUnit.SECONDS).build();

    public ConnectionTester(MessagingConnections connections) {
        this.connections = connections;
    }

    /**
     * The connection factories of one test. Named connections of the draft get their own factories,
     * closed after the test, so testing never touches the connections of the running routes.
     */
    private final class Factories implements AutoCloseable {

        private final OmbProperties config;
        private final Map<String, org.springframework.amqp.rabbit.connection.ConnectionFactory> rabbit = new HashMap<>();
        private final Map<String, jakarta.jms.ConnectionFactory> ibmMq = new HashMap<>();

        Factories(OmbProperties config) {
            this.config = config;
        }

        org.springframework.amqp.rabbit.connection.ConnectionFactory rabbit(EndpointDefinition endpoint) {
            String name = NamedConnections.nameOf(endpoint);
            if (NamedConnections.DEFAULT.equals(name)) {
                return connections.rabbit(name, null).factory();
            }
            return rabbit.computeIfAbsent(name, n -> MessagingConnections.newRabbitFactory(n + "-test",
                    config.rabbitmq().connections().get(n)));
        }

        jakarta.jms.ConnectionFactory ibmMq(EndpointDefinition endpoint) {
            String name = NamedConnections.nameOf(endpoint);
            if (NamedConnections.DEFAULT.equals(name)) {
                return connections.ibmMq(name, null).factory();
            }
            return ibmMq.computeIfAbsent(name, n -> MessagingConnections.newIbmMqFactory(
                    config.ibmmq().connections().get(n)));
        }

        @Override
        public void close() {
            rabbit.values().forEach(f -> ((org.springframework.amqp.rabbit.connection.CachingConnectionFactory) f).destroy());
        }
    }

    /** Checks every endpoint of the (resolved) configuration, in route order: source, target, dead letter. */
    public List<Check> test(OmbProperties config) {
        List<Check> checks = new ArrayList<>();
        try (Factories factories = new Factories(config)) {
            for (BridgeRouteDefinition route : config.routes()) {
                checks.add(check(route.id(), "source", route.source(), true, config, factories));
                checks.add(check(route.id(), "target", route.target(), false, config, factories));
                if (route.deadLetter() != null) {
                    checks.add(check(route.id(), "dead-letter", route.deadLetter(), false, config, factories));
                }
            }
        }
        return checks;
    }

    private Check check(String route, String role, EndpointDefinition endpoint, boolean source, OmbProperties config,
            Factories factories) {
        String description = RouteOverview.describe(endpoint);
        try {
            String detail = switch (endpoint.type()) {
                case RABBITMQ -> rabbit(factories.rabbit(endpoint), endpoint, source);
                case IBMMQ -> ibmMq(factories.ibmMq(endpoint), endpoint.queue(), source);
                case SMB -> smb(config.smb().get(endpoint.connection()), endpoint.directory());
                case SFTP -> sftp(config, endpoint);
                case SERVICEBUS -> serviceBus(config.servicebus().get(endpoint.connection()), endpoint, source);
            };
            return new Check(route, role, description, true, detail);
        } catch (Exception e) {
            String tls = endpoint.type() == EndpointType.RABBITMQ || endpoint.type() == EndpointType.IBMMQ
                    ? TlsErrors.explain(e, endpoint.type() == EndpointType.IBMMQ) : null;
            return new Check(route, role, description, false, tls != null ? tls : message(e));
        }
    }

    private String rabbit(org.springframework.amqp.rabbit.connection.ConnectionFactory rabbitMq,
            EndpointDefinition endpoint, boolean source) throws Exception {
        boolean exchange = !source && endpoint.exchange() != null && !endpoint.exchange().isEmpty();
        // A failed passive declaration closes the channel, so every check uses its own.
        try (org.springframework.amqp.rabbit.connection.Connection connection = rabbitMq.createConnection();
                Channel channel = connection.createChannel(false)) {
            if (exchange) {
                channel.exchangeDeclarePassive(endpoint.exchange());
                return "exchange " + endpoint.exchange() + " exists";
            }
            String queue = source ? endpoint.queue() : endpoint.publishRoutingKey();
            int messages = channel.queueDeclarePassive(queue).getMessageCount();
            return "queue " + queue + " exists (" + messages + " messages)";
        } catch (java.io.IOException e) {
            String what = exchange ? "exchange " + endpoint.exchange()
                    : "queue " + (source ? endpoint.queue() : endpoint.publishRoutingKey());
            throw new IllegalStateException(what + " not found or not accessible: " + message(e), e);
        }
    }

    private String ibmMq(jakarta.jms.ConnectionFactory ibmMq, String queue, boolean source) throws JMSException {
        try (jakarta.jms.Connection connection = ibmMq.createConnection();
                Session session = connection.createSession(false, Session.AUTO_ACKNOWLEDGE)) {
            jakarta.jms.Queue destination = session.createQueue("queue:///" + queue);
            if (source) {
                try (QueueBrowser browser = session.createBrowser(destination)) {
                    browser.getEnumeration().hasMoreElements();
                }
                return "queue " + queue + " can be read";
            }
            session.createProducer(destination).close();
            return "queue " + queue + " can be written";
        } catch (JMSException e) {
            throw new IllegalStateException("queue " + queue + ": " + message(e), e);
        }
    }

    private String smb(SmbConnection connection, String directory) throws Exception {
        String path = directory.replace('/', '\\').replaceAll("^\\\\+|\\\\+$", "");
        try (SMBClient client = new SMBClient(smbConfig);
                Connection smb = client.connect(connection.host(), connection.port())) {
            com.hierynomus.smbj.session.Session session = smb.authenticate(new AuthenticationContext(connection.username(),
                    connection.password().toCharArray(), connection.domain()));
            try (Share share = session.connectShare(connection.share())) {
                if (share instanceof DiskShare disk && !path.isEmpty() && !disk.folderExists(path)) {
                    return "share " + connection.share() + " reachable; directory " + directory
                            + " does not exist yet and is created on first use";
                }
                return "share " + connection.share() + " reachable, directory " + directory + " exists";
            }
        }
    }

    private String sftp(OmbProperties config, EndpointDefinition endpoint) {
        String server = "server " + config.sftp().get(endpoint.connection()).host() + " reachable";
        try (FileShare share = FileShare.open(config, endpoint)) {
            if (share.fileExists(FileShare.directory(endpoint))) {
                throw new IllegalStateException(endpoint.directory() + " is a file, not a directory");
            }
            return share.folderExists(FileShare.directory(endpoint))
                    ? server + ", directory " + endpoint.directory() + " exists"
                    : server + "; directory " + endpoint.directory() + " does not exist yet and is created on first use";
        }
    }

    /**
     * Opens a receive link (source) or a send link (target) to the queue, topic or subscription. This
     * fails when it does not exist, or when the credentials do not have Listen or Send rights. The
     * class peeks a source, so it locks and removes no message. A session source accepts the next
     * session, if there is one, and releases it with no change.
     */
    private String serviceBus(ServiceBusConnection connection, EndpointDefinition endpoint, boolean source) {
        try {
            return serviceBusCheck(connection, endpoint, source);
        } catch (RuntimeException e) {
            if (!answered(e) && has(e, java.util.concurrent.TimeoutException.class)) {
                throw new IllegalStateException("no answer from Service Bus within 10 s; check the namespace, "
                        + "network access and credentials", e);
            }
            throw e;
        }
    }

    private String serviceBusCheck(ServiceBusConnection connection, EndpointDefinition endpoint, boolean source) {
        ServiceBusClientBuilder builder = ServiceBusSender.newBuilder(connection)
                .retryOptions(new AmqpRetryOptions().setMaxRetries(0).setTryTimeout(Duration.ofSeconds(10)));
        String entity = endpoint.queue() != null ? "queue " + endpoint.queue()
                : "topic " + endpoint.topic() + (endpoint.subscription() == null ? "" : ", subscription " + endpoint.subscription());
        if (!source) {
            ServiceBusClientBuilder.ServiceBusSenderClientBuilder sender = builder.sender();
            try (ServiceBusSenderClient client = (endpoint.queue() != null ? sender.queueName(endpoint.queue())
                    : sender.topicName(endpoint.topic())).buildClient()) {
                client.createMessageBatch();
                return entity + " can be written";
            }
        }
        if (Boolean.TRUE.equals(endpoint.sessions())) {
            ServiceBusClientBuilder.ServiceBusSessionReceiverClientBuilder receiver = builder.sessionReceiver();
            receiver = endpoint.queue() != null ? receiver.queueName(endpoint.queue())
                    : receiver.topicName(endpoint.topic()).subscriptionName(endpoint.subscription());
            try (ServiceBusSessionReceiverClient client = receiver.buildClient()) {
                try (ServiceBusReceiverClient session = client.acceptNextSession()) {
                    session.peekMessage();
                    return entity + " can be read (sessions)";
                } catch (RuntimeException e) {
                    // Service Bus itself answers with a timeout when no session has messages.
                    if (answeredWithTimeout(e)) {
                        return entity + " can be read (sessions; no session waiting)";
                    }
                    throw e;
                }
            }
        }
        ServiceBusClientBuilder.ServiceBusReceiverClientBuilder receiver = builder.receiver();
        receiver = endpoint.queue() != null ? receiver.queueName(endpoint.queue())
                : receiver.topicName(endpoint.topic()).subscriptionName(endpoint.subscription());
        try (ServiceBusReceiverClient client = receiver.buildClient()) {
            client.peekMessage();
            return entity + " can be read";
        }
    }

    /** Whether Service Bus answered with its own timeout, as opposed to not answering at all. */
    private static boolean answeredWithTimeout(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof AmqpException amqp && amqp.getErrorCondition() == AmqpErrorCondition.TIMEOUT_ERROR) {
                return true;
            }
        }
        return false;
    }

    /** Whether Service Bus answered at all (any error it sent back). */
    private static boolean answered(Throwable e) {
        return has(e, AmqpException.class) || has(e, UnsupportedOperationException.class);
    }

    private static boolean has(Throwable e, Class<? extends Throwable> type) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return true;
            }
        }
        return false;
    }

    private static String message(Throwable e) {
        StringBuilder text = new StringBuilder();
        for (Throwable t = e; t != null && text.length() < 300; t = t.getCause()) {
            if (t.getMessage() != null && !text.toString().contains(t.getMessage())) {
                text.append(text.isEmpty() ? "" : "; ").append(t.getMessage());
            }
        }
        return text.isEmpty() ? e.getClass().getSimpleName() : text.toString();
    }
}
