package io.github.tokitaari.omb.config;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.core.env.Environment;

/**
 * Rules for configuration edited at runtime. Passwords and Service Bus connection strings are never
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
        return new OmbProperties(config.routes(), smb, servicebus);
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
        return new OmbProperties(config.routes(), smb, servicebus);
    }
}
