package io.github.tokitaari.omb.configstore;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.Share;
import com.rabbitmq.client.Channel;
import io.github.tokitaari.omb.config.BridgeRouteDefinition;
import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.config.SmbConnection;
import io.github.tokitaari.omb.ui.RouteOverview;
import jakarta.jms.JMSException;
import jakarta.jms.QueueBrowser;
import jakarta.jms.Session;

/**
 * Checks, before a configuration is applied, that the queues, exchanges and SMB shares of every
 * route exist and can be reached with the configured credentials. Nothing is sent or received:
 * RabbitMQ queues and exchanges are declared passively, IBM MQ source queues are opened for
 * browsing and other IBM MQ queues for putting, SMB shares are connected.
 */
public class ConnectionTester {

    /** The result for one endpoint of one route. */
    public record Check(String route, String role, String endpoint, boolean ok, String detail) {
    }

    private final jakarta.jms.ConnectionFactory ibmMq;
    private final org.springframework.amqp.rabbit.connection.ConnectionFactory rabbitMq;
    private final SmbConfig smbConfig = SmbConfig.builder().withTimeout(5, TimeUnit.SECONDS).build();

    public ConnectionTester(jakarta.jms.ConnectionFactory ibmMq,
            org.springframework.amqp.rabbit.connection.ConnectionFactory rabbitMq) {
        this.ibmMq = ibmMq;
        this.rabbitMq = rabbitMq;
    }

    /** Checks every endpoint of the (resolved) configuration, in route order: source, target, dead letter. */
    public List<Check> test(OmbProperties config) {
        List<Check> checks = new ArrayList<>();
        for (BridgeRouteDefinition route : config.routes()) {
            checks.add(check(route.id(), "source", route.source(), true, config));
            checks.add(check(route.id(), "target", route.target(), false, config));
            if (route.deadLetter() != null) {
                checks.add(check(route.id(), "dead-letter", route.deadLetter(), false, config));
            }
        }
        return checks;
    }

    private Check check(String route, String role, EndpointDefinition endpoint, boolean source, OmbProperties config) {
        String description = RouteOverview.describe(endpoint);
        try {
            String detail = switch (endpoint.type()) {
                case RABBITMQ -> rabbit(endpoint, source);
                case IBMMQ -> ibmMq(endpoint.queue(), source);
                case SMB -> smb(config.smb().get(endpoint.connection()), endpoint.directory());
            };
            return new Check(route, role, description, true, detail);
        } catch (Exception e) {
            return new Check(route, role, description, false, message(e));
        }
    }

    private String rabbit(EndpointDefinition endpoint, boolean source) throws Exception {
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

    private String ibmMq(String queue, boolean source) throws JMSException {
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
