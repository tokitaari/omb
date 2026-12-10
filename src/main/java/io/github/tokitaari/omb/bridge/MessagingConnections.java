package io.github.tokitaari.omb.bridge;

import java.time.Duration;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Stream;

import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.EndpointType;
import io.github.tokitaari.omb.config.IbmMqConnection;
import io.github.tokitaari.omb.config.NamedConnections;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.config.RabbitMqConnection;
import io.github.tokitaari.omb.ibmmq.IbmMqConfiguration;
import jakarta.jms.JMSException;
import org.apache.camel.CamelContext;
import org.apache.camel.component.springrabbit.SpringRabbitMQComponent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.amqp.rabbit.connection.CachingConnectionFactory;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.springframework.amqp.rabbit.core.RabbitTemplate;

/**
 * The RabbitMQ and IBM MQ connections of the bridge: the connection from the deployment settings
 * ({@value NamedConnections#DEFAULT}) and the named connections of the route configuration.
 *
 * <p>Each named connection gets its own connection factory and its own Camel component (for
 * example {@code ibmmq-central-1}), configured like the default one: cached and transacted for IBM
 * MQ, publisher confirms and returns for RabbitMQ. A connection is identified by its name and
 * settings: changed settings get a new factory and component, so routes still running on the old
 * settings are not disturbed. {@link #retain(OmbProperties)} closes what the active configuration
 * no longer uses.
 */
public class MessagingConnections implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(MessagingConnections.class);

    /** The default IBM MQ component, registered by {@link IbmMqConfiguration}. */
    public static final String DEFAULT_IBMMQ_COMPONENT = "ibmmq";

    /** The default RabbitMQ component, configured by Camel from the Spring RabbitMQ connection factory. */
    public static final String DEFAULT_RABBITMQ_COMPONENT = "spring-rabbitmq";

    /** A RabbitMQ connection: its Camel component (for consuming), factory and reliable sender. */
    public record Rabbit(String component, ConnectionFactory factory, ReliableRabbitSender sender) {
    }

    /** An IBM MQ connection: its Camel component and its (cached) JMS connection factory. */
    public record IbmMq(String component, jakarta.jms.ConnectionFactory factory) {
    }

    private record Key(String name, Object settings) {
    }

    private final CamelContext camel;
    private final ConnectionFactory defaultRabbitFactory;
    private final ReliableRabbitSender defaultRabbitSender;
    private final jakarta.jms.ConnectionFactory defaultIbmMqFactory;
    private final Duration confirmTimeout;
    private final Map<Key, Rabbit> rabbit = new LinkedHashMap<>();
    private final Map<Key, IbmMq> ibmMq = new LinkedHashMap<>();
    private int sequence;

    public MessagingConnections(CamelContext camel, ConnectionFactory defaultRabbitFactory,
            ReliableRabbitSender defaultRabbitSender, jakarta.jms.ConnectionFactory defaultIbmMqFactory,
            Duration confirmTimeout) {
        this.camel = camel;
        this.defaultRabbitFactory = defaultRabbitFactory;
        this.defaultRabbitSender = defaultRabbitSender;
        this.defaultIbmMqFactory = defaultIbmMqFactory;
        this.confirmTimeout = confirmTimeout;
    }

    /** The RabbitMQ connection of a RabbitMQ endpoint of the configuration. */
    public Rabbit rabbit(EndpointDefinition endpoint, OmbProperties config) {
        String name = NamedConnections.nameOf(endpoint);
        return rabbit(name, config.rabbitmq().connections().get(name));
    }

    /** The RabbitMQ connection of the name; {@code settings} is null for the default connection. */
    public synchronized Rabbit rabbit(String name, RabbitMqConnection settings) {
        if (NamedConnections.DEFAULT.equals(name)) {
            return new Rabbit(DEFAULT_RABBITMQ_COMPONENT, defaultRabbitFactory, defaultRabbitSender);
        }
        Objects.requireNonNull(settings, () -> "rabbitmq connection '" + name + "' is not defined");
        return rabbit.computeIfAbsent(new Key(name, settings), key -> {
            CachingConnectionFactory factory = newRabbitFactory(name, settings);
            String component = componentName("spring-rabbitmq", name);
            SpringRabbitMQComponent camelComponent = new SpringRabbitMQComponent();
            camelComponent.setConnectionFactory(factory);
            camel.addComponent(component, camelComponent);
            LOG.info("Opened RabbitMQ connection '{}' ({}) as Camel component {}", name, settings, component);
            return new Rabbit(component, factory, sender(factory, confirmTimeout));
        });
    }

    /** The IBM MQ connection of an IBM MQ endpoint of the configuration. */
    public IbmMq ibmMq(EndpointDefinition endpoint, OmbProperties config) {
        String name = NamedConnections.nameOf(endpoint);
        return ibmMq(name, config.ibmmq().connections().get(name));
    }

    /** The IBM MQ connection of the name; {@code settings} is null for the default connection. */
    public synchronized IbmMq ibmMq(String name, IbmMqConnection settings) {
        if (NamedConnections.DEFAULT.equals(name)) {
            return new IbmMq(DEFAULT_IBMMQ_COMPONENT, defaultIbmMqFactory);
        }
        Objects.requireNonNull(settings, () -> "ibmmq connection '" + name + "' is not defined");
        return ibmMq.computeIfAbsent(new Key(name, settings), key -> {
            org.springframework.jms.connection.CachingConnectionFactory factory =
                    IbmMqConfiguration.cachingConnectionFactory(newIbmMqFactory(settings));
            String component = componentName("ibmmq", name);
            camel.addComponent(component, IbmMqConfiguration.transactedComponent(factory));
            LOG.info("Opened IBM MQ connection '{}' ({}) as Camel component {}", name, settings, component);
            return new IbmMq(component, factory);
        });
    }

    /**
     * Closes the named connections that the configuration does not use with the same settings. Call
     * it after the routes of an older configuration have been stopped.
     */
    public synchronized void retain(OmbProperties config) {
        Set<Key> used = new HashSet<>();
        config.routes().stream()
                .flatMap(route -> Stream.of(route.source(), route.target(), route.deadLetter()))
                .filter(Objects::nonNull)
                .filter(endpoint -> !NamedConnections.usesDefault(endpoint))
                .forEach(endpoint -> {
                    String name = NamedConnections.nameOf(endpoint);
                    if (endpoint.type() == EndpointType.RABBITMQ) {
                        used.add(new Key(name, config.rabbitmq().connections().get(name)));
                    } else if (endpoint.type() == EndpointType.IBMMQ) {
                        used.add(new Key(name, config.ibmmq().connections().get(name)));
                    }
                });
        rabbit.entrySet().removeIf(entry -> !used.contains(entry.getKey()) && closeRabbit(entry.getKey(), entry.getValue()));
        ibmMq.entrySet().removeIf(entry -> !used.contains(entry.getKey()) && closeIbmMq(entry.getKey(), entry.getValue()));
    }

    /** The named connections that are open, as {@code rabbitmq:partner} / {@code ibmmq:central}. */
    public synchronized Map<String, Object> open() {
        Map<String, Object> open = new LinkedHashMap<>();
        rabbit.forEach((key, value) -> open.put("rabbitmq:" + key.name(), value));
        ibmMq.forEach((key, value) -> open.put("ibmmq:" + key.name(), value));
        return open;
    }

    @Override
    public synchronized void close() {
        retain(new OmbProperties(List.of(), Map.of()));
    }

    private boolean closeRabbit(Key key, Rabbit connection) {
        stopComponent(connection.component());
        ((CachingConnectionFactory) connection.factory()).destroy();
        LOG.info("Closed RabbitMQ connection '{}' ({})", key.name(), key.settings());
        return true;
    }

    private boolean closeIbmMq(Key key, IbmMq connection) {
        stopComponent(connection.component());
        ((org.springframework.jms.connection.CachingConnectionFactory) connection.factory()).destroy();
        LOG.info("Closed IBM MQ connection '{}' ({})", key.name(), key.settings());
        return true;
    }

    private void stopComponent(String component) {
        try {
            org.apache.camel.Component removed = camel.removeComponent(component);
            if (removed != null) {
                removed.stop();
            }
        } catch (RuntimeException e) {
            LOG.warn("Could not remove Camel component {}", component, e);
        }
    }

    /** A Camel component name for the connection; the sequence keeps names unique when settings change. */
    private String componentName(String prefix, String name) {
        return prefix + "-" + name.toLowerCase().replace('_', '-') + "-" + (++sequence);
    }

    /** A connection factory for a named RabbitMQ broker, with publisher confirms and returns. */
    public static CachingConnectionFactory newRabbitFactory(String name, RabbitMqConnection settings) {
        CachingConnectionFactory factory = new CachingConnectionFactory(settings.host(), settings.port());
        factory.setVirtualHost(settings.virtualHost());
        factory.setUsername(settings.username());
        factory.setPassword(settings.password());
        factory.setConnectionTimeout(10_000);
        // Required for guaranteed delivery (see ReliableRabbitSender).
        factory.setPublisherConfirmType(CachingConnectionFactory.ConfirmType.CORRELATED);
        factory.setPublisherReturns(true);
        factory.setConnectionNameStrategy(f -> "omb-" + name);
        return factory;
    }

    /** An uncached JMS connection factory for a named queue manager. */
    public static jakarta.jms.ConnectionFactory newIbmMqFactory(IbmMqConnection settings) {
        try {
            return IbmMqConfiguration.mqConnectionFactory(settings.queueManager(), settings.channel(),
                    settings.connName(), settings.user(), settings.password());
        } catch (JMSException e) {
            throw new IllegalStateException("ibmmq connection settings " + settings + " are invalid: " + e.getMessage(), e);
        }
    }

    static ReliableRabbitSender sender(ConnectionFactory factory, Duration confirmTimeout) {
        RabbitTemplate template = new RabbitTemplate(factory);
        template.setMandatory(true);
        return new ReliableRabbitSender(template, confirmTimeout);
    }
}
