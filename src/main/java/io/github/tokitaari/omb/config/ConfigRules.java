package io.github.tokitaari.omb.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.core.env.Environment;

/**
 * Rules for configuration edited at runtime. Passwords (SMB, RabbitMQ, IBM MQ) and Service Bus connection strings are never
 * stored: the configuration holds a reference such as {@code ${OMB_SMB_NAS_PASSWORD}}, resolved from
 * the environment (the Kubernetes Secret) when the configuration is applied.
 */
public class ConfigRules {

    private static final Pattern REFERENCE = Pattern.compile("\\$\\{([A-Za-z0-9_.-]+)}");

    private final Environment environment;

    public ConfigRules(Environment environment) {
        this.environment = environment;
    }

    public List<String> check(OmbProperties config) {
        List<String> errors = new ArrayList<>();
        config.smb().forEach((name, connection) -> {
            String password = connection.password();
            if (password.isEmpty()) {
                return;
            }
            Matcher reference = REFERENCE.matcher(password);
            if (!reference.matches()) {
                errors.add("omb.smb." + name + ".password: write a reference such as ${OMB_SMB_"
                        + name.toUpperCase().replaceAll("[^A-Z0-9]", "_")
                        + "_PASSWORD} and put the password into the Kubernetes Secret, not the password itself");
            } else if (!environment.containsProperty(reference.group(1))) {
                errors.add("omb.smb." + name + ".password: variable " + reference.group(1) + " is not set");
            }
        });
        config.servicebus().forEach((name, connection) -> {
            if (connection.usesEntraId()) {
                noPlaceholder(errors, "omb.servicebus." + name + ".namespace", connection.namespace());
                return;
            }
            Matcher reference = REFERENCE.matcher(connection.connectionString());
            if (!reference.matches()) {
                errors.add("omb.servicebus." + name + ".connection-string: write a reference such as ${OMB_SERVICEBUS_"
                        + name.toUpperCase().replaceAll("[^A-Z0-9]", "_")
                        + "_CONNECTION_STRING} and put the connection string into the Kubernetes Secret,"
                        + " not the connection string itself");
            } else if (!environment.containsProperty(reference.group(1))) {
                errors.add("omb.servicebus." + name + ".connection-string: variable " + reference.group(1) + " is not set");
            }
        });
        config.rabbitmq().connections().forEach((name, c) -> {
            String path = "omb.rabbitmq.connections." + name;
            password(errors, path, "OMB_RABBITMQ_" + variablePart(name) + "_PASSWORD", c.password());
            noPlaceholder(errors, path + ".host", c.host());
            noPlaceholder(errors, path + ".virtual-host", c.virtualHost());
            noPlaceholder(errors, path + ".username", c.username());
        });
        config.ibmmq().connections().forEach((name, c) -> {
            String path = "omb.ibmmq.connections." + name;
            password(errors, path, "OMB_IBMMQ_" + variablePart(name) + "_PASSWORD", c.password());
            noPlaceholder(errors, path + ".queue-manager", c.queueManager());
            noPlaceholder(errors, path + ".channel", c.channel());
            noPlaceholder(errors, path + ".conn-name", c.connName());
            noPlaceholder(errors, path + ".user", c.user());
        });
        config.smb().forEach((name, c) -> {
            noPlaceholder(errors, "omb.smb." + name + ".host", c.host());
            noPlaceholder(errors, "omb.smb." + name + ".share", c.share());
            noPlaceholder(errors, "omb.smb." + name + ".username", c.username());
            noPlaceholder(errors, "omb.smb." + name + ".domain", c.domain());
        });
        for (int i = 0; i < config.routes().size(); i++) {
            BridgeRouteDefinition route = config.routes().get(i);
            endpoint(errors, "omb.routes[" + i + "].source", route.source());
            endpoint(errors, "omb.routes[" + i + "].target", route.target());
            endpoint(errors, "omb.routes[" + i + "].dead-letter", route.deadLetter());
        }
        return errors;
    }

    /** A password must be empty or a reference to a variable that is set. */
    private void password(List<String> errors, String path, String example, String password) {
        if (password.isEmpty()) {
            return;
        }
        Matcher reference = REFERENCE.matcher(password);
        if (!reference.matches()) {
            errors.add(path + ".password: write a reference such as ${" + example
                    + "} and put the password into the Kubernetes Secret, not the password itself");
        } else if (!environment.containsProperty(reference.group(1))) {
            errors.add(path + ".password: variable " + reference.group(1) + " is not set");
        }
    }

    private static String variablePart(String name) {
        return name.toUpperCase().replaceAll("[^A-Z0-9]", "_");
    }

    /** Camel expressions (filter, transform, file-name) may use ${...}; names and addresses may not. */
    private static void endpoint(List<String> errors, String path, EndpointDefinition endpoint) {
        if (endpoint == null) {
            return;
        }
        noPlaceholder(errors, path + ".queue", endpoint.queue());
        noPlaceholder(errors, path + ".exchange", endpoint.exchange());
        noPlaceholder(errors, path + ".routing-key", endpoint.routingKey());
        noPlaceholder(errors, path + ".connection", endpoint.connection());
        noPlaceholder(errors, path + ".directory", endpoint.directory());
        noPlaceholder(errors, path + ".topic", endpoint.topic());
        noPlaceholder(errors, path + ".subscription", endpoint.subscription());
    }

    private static void noPlaceholder(List<String> errors, String path, String value) {
        if (value != null && value.contains("${")) {
            errors.add(path + ": placeholders such as ${...} are only resolved in password and connection-string");
        }
    }

    /** The configuration with all password references replaced by their values. */
    public OmbProperties resolve(OmbProperties config) {
        Map<String, SmbConnection> smb = new LinkedHashMap<>();
        config.smb().forEach((name, c) -> smb.put(name, new SmbConnection(c.host(), c.port(), c.share(),
                c.username(), environment.resolveRequiredPlaceholders(c.password()), c.domain())));
        Map<String, ServiceBusConnection> servicebus = new LinkedHashMap<>();
        config.servicebus().forEach((name, c) -> servicebus.put(name, c.usesEntraId() ? c
                : new ServiceBusConnection(environment.resolveRequiredPlaceholders(c.connectionString()), null)));
        Map<String, RabbitMqConnection> rabbitmq = new LinkedHashMap<>();
        config.rabbitmq().connections().forEach((name, c) -> rabbitmq.put(name, new RabbitMqConnection(c.host(), c.port(),
                c.virtualHost(), c.username(), environment.resolveRequiredPlaceholders(c.password()))));
        Map<String, IbmMqConnection> ibmmq = new LinkedHashMap<>();
        config.ibmmq().connections().forEach((name, c) -> ibmmq.put(name, new IbmMqConnection(c.queueManager(),
                c.channel(), c.connName(), c.user(), environment.resolveRequiredPlaceholders(c.password()))));
        return new OmbProperties(config.routes(), smb, servicebus, new RabbitMqConnections(rabbitmq),
                new IbmMqConnections(ibmmq));
    }

    /** Hides passwords that are not references, e.g. from configuration files with plain values. */
    public static OmbProperties maskPasswords(OmbProperties config) {
        Map<String, SmbConnection> smb = new LinkedHashMap<>();
        config.smb().forEach((name, c) -> smb.put(name, new SmbConnection(c.host(), c.port(), c.share(),
                c.username(), c.password().isEmpty() || REFERENCE.matcher(c.password()).matches()
                        ? c.password() : "******", c.domain())));
        Map<String, ServiceBusConnection> servicebus = new LinkedHashMap<>();
        config.servicebus().forEach((name, c) -> servicebus.put(name,
                c.usesEntraId() || REFERENCE.matcher(c.connectionString()).matches() ? c
                        : new ServiceBusConnection("******", null)));
        Map<String, RabbitMqConnection> rabbitmq = new LinkedHashMap<>();
        config.rabbitmq().connections().forEach((name, c) -> rabbitmq.put(name, new RabbitMqConnection(c.host(), c.port(),
                c.virtualHost(), c.username(), mask(c.password()))));
        Map<String, IbmMqConnection> ibmmq = new LinkedHashMap<>();
        config.ibmmq().connections().forEach((name, c) -> ibmmq.put(name, new IbmMqConnection(c.queueManager(),
                c.channel(), c.connName(), c.user(), mask(c.password()))));
        return new OmbProperties(config.routes(), smb, servicebus, new RabbitMqConnections(rabbitmq),
                new IbmMqConnections(ibmmq));
    }

    private static String mask(String password) {
        return password.isEmpty() || REFERENCE.matcher(password).matches() ? password : "******";
    }
}
