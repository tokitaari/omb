package io.github.tokitaari.omb.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.core.env.Environment;

/**
 * Rules for configuration that you edit at runtime. The configuration never stores passwords (SMB, SFTP,
 * RabbitMQ, IBM MQ, TLS stores and keys) or Service Bus connection strings. It has a reference such
 * as {@code ${OMB_SMB_NAS_PASSWORD}}. When the bridge applies the configuration, it gets the value
 * from the environment (the Kubernetes Secret).
 */
public class ConfigRules {

    private static final Pattern REFERENCE = Pattern.compile("\\$\\{([A-Za-z0-9_.-]+)}");

    private final Environment environment;

    public ConfigRules(Environment environment) {
        this.environment = environment;
    }

    /** The errors of the configuration, each with its path. Empty if the configuration is valid. */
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
            tls(errors, path + ".tls", "OMB_RABBITMQ_" + variablePart(name), c.tls());
        });
        config.ibmmq().connections().forEach((name, c) -> {
            String path = "omb.ibmmq.connections." + name;
            password(errors, path, "OMB_IBMMQ_" + variablePart(name) + "_PASSWORD", c.password());
            noPlaceholder(errors, path + ".queue-manager", c.queueManager());
            noPlaceholder(errors, path + ".channel", c.channel());
            noPlaceholder(errors, path + ".conn-name", c.connName());
            noPlaceholder(errors, path + ".user", c.user());
            tls(errors, path + ".tls", "OMB_IBMMQ_" + variablePart(name), c.tls());
        });
        config.smb().forEach((name, c) -> {
            noPlaceholder(errors, "omb.smb." + name + ".host", c.host());
            noPlaceholder(errors, "omb.smb." + name + ".share", c.share());
            noPlaceholder(errors, "omb.smb." + name + ".username", c.username());
            noPlaceholder(errors, "omb.smb." + name + ".domain", c.domain());
        });
        config.sftp().forEach((name, c) -> {
            String path = "omb.sftp." + name;
            String variablePrefix = "OMB_SFTP_" + variablePart(name);
            password(errors, path, variablePrefix + "_PASSWORD", c.password());
            secret(errors, path + ".private-key-password", variablePrefix + "_PRIVATE_KEY_PASSWORD",
                    c.privateKeyPassword());
            readableFile(errors, path + ".private-key", c.privateKey(), true);
            noPlaceholder(errors, path + ".host", c.host());
            noPlaceholder(errors, path + ".username", c.username());
        });
        for (int i = 0; i < config.routes().size(); i++) {
            BridgeRouteDefinition route = config.routes().get(i);
            endpoint(errors, "omb.routes[" + i + "].source", route.source());
            endpoint(errors, "omb.routes[" + i + "].target", route.target());
            endpoint(errors, "omb.routes[" + i + "].dead-letter", route.deadLetter());
        }
        // Routes that you edit at runtime can use only message data in expressions. There is no exception here.
        errors.addAll(ExpressionPolicy.check(config));
        errors.addAll(checkDefaultConnections(config));
        return errors;
    }

    /**
     * Endpoints must not use a default RabbitMQ or IBM MQ connection that is switched off
     * ({@code omb.rabbitmq.enabled}, {@code omb.ibmmq.enabled}). Also checked for configuration files.
     */
    public List<String> checkDefaultConnections(OmbProperties config) {
        DefaultConnections defaults = DefaultConnections.of(environment);
        List<String> errors = new ArrayList<>();
        for (int i = 0; i < config.routes().size(); i++) {
            BridgeRouteDefinition route = config.routes().get(i);
            String path = "omb.routes[" + i + "].";
            for (var role : new String[] {"source", "target", "dead-letter"}) {
                EndpointDefinition endpoint = switch (role) {
                    case "source" -> route.source();
                    case "target" -> route.target();
                    default -> route.deadLetter();
                };
                String problem = defaults.problem(endpoint);
                if (problem != null) {
                    errors.add(path + role + ": " + problem);
                }
            }
        }
        return errors;
    }

    /** A password must be empty or a reference to a variable that is set. */
    private void password(List<String> errors, String path, String example, String password) {
        secret(errors, path + ".password", example, password);
    }

    /** TLS files must be readable, their passwords references; ${...} is refused in all other TLS settings. */
    private void tls(List<String> errors, String path, String variablePrefix, TlsSettings tls) {
        if (tls == null) {
            return;
        }
        Map<String, String> files = new LinkedHashMap<>();
        files.put("ca", tls.ca());
        files.put("truststore", tls.truststore());
        files.put("certificate", tls.certificate());
        files.put("private-key", tls.privateKey());
        files.put("keystore", tls.keystore());
        files.forEach((key, file) -> readableFile(errors, path + "." + key, file, tls.enabled()));
        secret(errors, path + ".truststore-password", variablePrefix + "_TRUSTSTORE_PASSWORD", tls.truststorePassword());
        secret(errors, path + ".private-key-password", variablePrefix + "_PRIVATE_KEY_PASSWORD", tls.privateKeyPassword());
        secret(errors, path + ".keystore-password", variablePrefix + "_KEYSTORE_PASSWORD", tls.keystorePassword());
        noPlaceholder(errors, path + ".cipher-suite", tls.cipherSuite());
        noPlaceholder(errors, path + ".peer-name", tls.peerName());
    }

    /** A file setting must be empty or, if the bridge uses it, name a file that the bridge can read. */
    private static void readableFile(List<String> errors, String path, String file, boolean used) {
        if (file == null || file.isBlank()) {
            return;
        }
        if (file.contains("${")) {
            noPlaceholder(errors, path, file);
        } else if (used && !java.nio.file.Files.isReadable(java.nio.file.Path.of(file))) {
            errors.add(path + ": file " + file + " does not exist or is not readable");
        }
    }

    /** A secret setting must be empty or a reference to a variable that is set. */
    private void secret(List<String> errors, String path, String example, String value) {
        if (value.isEmpty()) {
            return;
        }
        Matcher reference = REFERENCE.matcher(value);
        if (!reference.matches()) {
            errors.add(path + ": write a reference such as ${" + example
                    + "} and put the password into the Kubernetes Secret, not the password itself");
        } else if (!environment.containsProperty(reference.group(1))) {
            errors.add(path + ": variable " + reference.group(1) + " is not set");
        }
    }

    private static String variablePart(String name) {
        return name.toUpperCase().replaceAll("[^A-Z0-9]", "_");
    }

    /** Camel expressions (filter, transform, file-name) can use ${...}. Names and addresses cannot. */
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
        config.rabbitmq().connections().forEach((name, c) -> rabbitmq.put(name,
                c.withPasswords(environment::resolveRequiredPlaceholders)));
        Map<String, IbmMqConnection> ibmmq = new LinkedHashMap<>();
        config.ibmmq().connections().forEach((name, c) -> ibmmq.put(name,
                c.withPasswords(environment::resolveRequiredPlaceholders)));
        return new OmbProperties(config.routes(), smb, servicebus, new RabbitMqConnections(rabbitmq),
                new IbmMqConnections(ibmmq), sftp(config, environment::resolveRequiredPlaceholders));
    }

    private static Map<String, SftpConnection> sftp(OmbProperties config,
            java.util.function.UnaryOperator<String> passwords) {
        Map<String, SftpConnection> sftp = new LinkedHashMap<>();
        config.sftp().forEach((name, c) -> sftp.put(name, c.withPasswords(passwords)));
        return sftp;
    }

    /** Hides passwords that are not references, for example from configuration files with plain values. */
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
        config.rabbitmq().connections().forEach((name, c) -> rabbitmq.put(name, c.withPasswords(ConfigRules::mask)));
        Map<String, IbmMqConnection> ibmmq = new LinkedHashMap<>();
        config.ibmmq().connections().forEach((name, c) -> ibmmq.put(name, c.withPasswords(ConfigRules::mask)));
        return new OmbProperties(config.routes(), smb, servicebus, new RabbitMqConnections(rabbitmq),
                new IbmMqConnections(ibmmq), sftp(config, ConfigRules::mask));
    }

    private static String mask(String password) {
        return password.isEmpty() || REFERENCE.matcher(password).matches() ? password : "******";
    }
}
