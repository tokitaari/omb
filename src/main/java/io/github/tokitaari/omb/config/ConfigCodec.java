package io.github.tokitaari.omb.config;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.RecordComponent;
import java.lang.reflect.Type;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import org.springframework.boot.context.properties.bind.BindException;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.representer.Representer;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

/**
 * Reads and writes the route configuration as YAML or JSON. This is {@code omb.routes} and the named
 * connections under {@code omb.smb}, {@code omb.sftp}, {@code omb.servicebus}, {@code omb.rabbitmq.connections} and
 * {@code omb.ibmmq.connections}. The read uses the same binding rules as the configuration files at
 * the start. It also reports keys that do not exist. Spring ignores them without a message.
 */
public class ConfigCodec {

    /** The configuration, or the errors that prevent reading it. */
    public record Result(OmbProperties config, List<String> errors) {

        public boolean valid() {
            return errors.isEmpty();
        }
    }

    private static final JsonMapper JSON = JsonMapper.builder().build();

    /** Reads a configuration and returns it with the errors that the read found. */
    public Result read(String text, ConfigFormat format) {
        Object document;
        try {
            document = format == ConfigFormat.JSON
                    ? JSON.readValue(text, Object.class)
                    : safeYaml().load(text);
        } catch (YAMLException | JacksonException e) {
            return error("syntax error: " + firstLine(e.getMessage()));
        }
        if (!(document instanceof Map<?, ?> root) || !root.containsKey("omb") || root.size() != 1) {
            return error("the document must start with the key 'omb'");
        }
        return bind(root.get("omb"));
    }

    /**
     * Reads the routes and named connections from a Spring configuration file, such as the
     * application.yml that the Helm chart renders. It ignores all other settings in the file.
     */
    public Result readSeed(String yaml) {
        Object document;
        try {
            document = safeYaml().load(yaml);
        } catch (YAMLException e) {
            return error("syntax error: " + firstLine(e.getMessage()));
        }
        if (!(document instanceof Map<?, ?> root) || !(root.get("omb") instanceof Map<?, ?> omb)) {
            return new Result(new OmbProperties(null, null), List.of());
        }
        Map<Object, Object> routesAndConnections = new LinkedHashMap<>();
        for (String key : List.of("routes", "smb", "sftp", "servicebus")) {
            if (omb.containsKey(key)) {
                routesAndConnections.put(key, omb.get(key));
            }
        }
        // Only the named connections: the other settings under omb.rabbitmq and omb.ibmmq belong to the deployment.
        for (String key : List.of("rabbitmq", "ibmmq")) {
            if (omb.get(key) instanceof Map<?, ?> settings && settings.get("connections") != null) {
                routesAndConnections.put(key, Map.of("connections", settings.get("connections")));
            }
        }
        return bind(routesAndConnections);
    }

    /**
     * Reads the content of the {@code omb} key given as a tree of maps and lists, such as
     * {@link #tree(OmbProperties)} returns.
     */
    public Result readTree(Object omb) {
        return bind(omb);
    }

    private Result bind(Object omb) {
        if (omb != null && !(omb instanceof Map<?, ?>)) {
            return error("omb must be a map with 'routes' and connections");
        }
        List<String> errors = new ArrayList<>();
        checkKeys("omb", omb, OmbProperties.class, errors);
        if (!errors.isEmpty()) {
            return new Result(null, errors);
        }
        Map<String, Object> flat = new LinkedHashMap<>();
        flatten("omb", omb, flat);
        try {
            OmbProperties config = new Binder(new MapConfigurationPropertySource(flat))
                    .bind("omb", OmbProperties.class)
                    .orElseGet(() -> new OmbProperties(null, null));
            return new Result(config, List.of());
        } catch (BindException e) {
            return error(describe(e));
        }
    }

    /** Writes the configuration in canonical form, without defaults. */
    public String write(OmbProperties config, ConfigFormat format) {
        Map<String, Object> document = Map.of("omb", toTree(config));
        if (format == ConfigFormat.JSON) {
            return JSON.writerWithDefaultPrettyPrinter().writeValueAsString(document) + "\n";
        }
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setIndicatorIndent(2);
        options.setIndentWithIndicator(true);
        options.setSplitLines(false);
        return new Yaml(new Representer(options), options).dump(document);
    }

    private static Yaml safeYaml() {
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        options.setMaxAliasesForCollections(10);
        return new Yaml(new SafeConstructor(options));
    }

    private static Result error(String message) {
        return new Result(null, List.of(message));
    }

    private static String firstLine(String message) {
        return message == null ? "" : message.lines().findFirst().orElse("").trim();
    }

    private static String describe(BindException e) {
        String property = e.getProperty() != null ? e.getProperty().getName().toString() : e.getName().toString();
        Throwable cause = e;
        while (cause.getCause() != null) {
            cause = cause.getCause();
        }
        String reason = cause.getMessage();
        if (cause instanceof IllegalArgumentException && reason != null
                && (reason.contains("No enum constant") || reason.contains("enum"))) {
            reason = "invalid value '" + (e.getProperty() == null ? "" : e.getProperty().getValue()) + "'";
        }
        return property + ": " + reason;
    }

    /** Reports keys the configuration model does not know, with their path. */
    private static void checkKeys(String path, Object node, Type type, List<String> errors) {
        if (node == null) {
            return;
        }
        Class<?> raw = rawClass(type);
        if (raw.isRecord()) {
            if (!(node instanceof Map<?, ?> map)) {
                errors.add(path + ": expected a map");
                return;
            }
            Map<String, RecordComponent> components = new LinkedHashMap<>();
            for (RecordComponent component : raw.getRecordComponents()) {
                components.put(kebab(component.getName()), component);
            }
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                RecordComponent component = components.get(key);
                if (component == null) {
                    errors.add(path + "." + key + ": unknown setting (allowed: " + String.join(", ", components.keySet()) + ")");
                } else {
                    checkKeys(path + "." + key, entry.getValue(), component.getGenericType(), errors);
                }
            }
        } else if (List.class.isAssignableFrom(raw)) {
            if (!(node instanceof List<?> list)) {
                errors.add(path + ": expected a list");
                return;
            }
            Type item = ((ParameterizedType) type).getActualTypeArguments()[0];
            for (int i = 0; i < list.size(); i++) {
                checkKeys(path + "[" + i + "]", list.get(i), item, errors);
            }
        } else if (Map.class.isAssignableFrom(raw)) {
            if (!(node instanceof Map<?, ?> map)) {
                errors.add(path + ": expected a map");
                return;
            }
            Type value = ((ParameterizedType) type).getActualTypeArguments()[1];
            map.forEach((key, v) -> checkKeys(path + "." + key, v, value, errors));
        } else if (node instanceof Map<?, ?> || node instanceof List<?>) {
            errors.add(path + ": expected a single value");
        }
    }

    private static Class<?> rawClass(Type type) {
        return type instanceof ParameterizedType p ? (Class<?>) p.getRawType() : (Class<?>) type;
    }

    static String kebab(String camel) {
        return camel.replaceAll("([a-z0-9])([A-Z])", "$1-$2").toLowerCase();
    }

    /** Flattens the tree into property names the Spring binder understands; map keys keep their case. */
    private static void flatten(String prefix, Object node, Map<String, Object> out) {
        if (node instanceof Map<?, ?> map) {
            map.forEach((key, value) -> {
                String name = String.valueOf(key);
                String child = name.matches("[a-z0-9-]+") ? prefix + "." + name : prefix + "[" + name + "]";
                flatten(child, value, out);
            });
        } else if (node instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                flatten(prefix + "[" + i + "]", list.get(i), out);
            }
        } else if (node != null) {
            out.put(prefix, String.valueOf(node));
        }
    }

    // ---- writing ------------------------------------------------------------------------

    /** The configuration as a mutable tree of maps and lists, as written (without the root key {@code omb}). */
    public Map<String, Object> tree(OmbProperties config) {
        return toTree(config);
    }

    private static Map<String, Object> toTree(OmbProperties config) {
        Map<String, Object> omb = new LinkedHashMap<>();
        if (!config.smb().isEmpty()) {
            Map<String, Object> smb = new LinkedHashMap<>();
            config.smb().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
                SmbConnection c = e.getValue();
                Map<String, Object> node = new LinkedHashMap<>();
                node.put("host", c.host());
                if (c.port() != 445) {
                    node.put("port", c.port());
                }
                node.put("share", c.share());
                node.put("username", c.username());
                if (!c.password().isEmpty()) {
                    node.put("password", c.password());
                }
                putIfSet(node, "domain", c.domain());
                smb.put(e.getKey(), node);
            });
            omb.put("smb", smb);
        }
        if (!config.sftp().isEmpty()) {
            Map<String, Object> sftp = new LinkedHashMap<>();
            config.sftp().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
                SftpConnection c = e.getValue();
                Map<String, Object> node = new LinkedHashMap<>();
                node.put("host", c.host());
                if (c.port() != 22) {
                    node.put("port", c.port());
                }
                node.put("username", c.username());
                putIfSet(node, "password", c.password());
                putIfSet(node, "private-key", c.privateKey());
                putIfSet(node, "private-key-password", c.privateKeyPassword());
                node.put("host-key", c.hostKey());
                sftp.put(e.getKey(), node);
            });
            omb.put("sftp", sftp);
        }
        if (!config.servicebus().isEmpty()) {
            Map<String, Object> servicebus = new LinkedHashMap<>();
            config.servicebus().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
                Map<String, Object> node = new LinkedHashMap<>();
                putIfSet(node, "connection-string", e.getValue().connectionString());
                putIfSet(node, "namespace", e.getValue().namespace());
                servicebus.put(e.getKey(), node);
            });
            omb.put("servicebus", servicebus);
        }
        if (!config.rabbitmq().connections().isEmpty()) {
            Map<String, Object> connections = new LinkedHashMap<>();
            config.rabbitmq().connections().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
                RabbitMqConnection c = e.getValue();
                Map<String, Object> node = new LinkedHashMap<>();
                node.put("host", c.host());
                if (c.port() != 5672) {
                    node.put("port", c.port());
                }
                if (!"/".equals(c.virtualHost())) {
                    node.put("virtual-host", c.virtualHost());
                }
                node.put("username", c.username());
                putIfSet(node, "password", c.password());
                putTls(node, c.tls());
                connections.put(e.getKey(), node);
            });
            omb.put("rabbitmq", new LinkedHashMap<>(Map.of("connections", connections)));
        }
        if (!config.ibmmq().connections().isEmpty()) {
            Map<String, Object> connections = new LinkedHashMap<>();
            config.ibmmq().connections().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
                IbmMqConnection c = e.getValue();
                Map<String, Object> node = new LinkedHashMap<>();
                node.put("queue-manager", c.queueManager());
                node.put("channel", c.channel());
                node.put("conn-name", c.connName());
                putIfSet(node, "user", c.user());
                putIfSet(node, "password", c.password());
                putTls(node, c.tls());
                connections.put(e.getKey(), node);
            });
            omb.put("ibmmq", new LinkedHashMap<>(Map.of("connections", connections)));
        }
        List<Object> routes = new ArrayList<>();
        for (BridgeRouteDefinition route : config.routes()) {
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("id", route.id());
            node.put("source", endpoint(route.source()));
            node.put("target", endpoint(route.target()));
            putIfSet(node, "filter", route.filter());
            putIfSet(node, "transform", route.transform());
            if (!route.redelivery().equals(RedeliveryPolicy.DEFAULT)) {
                Map<String, Object> redelivery = new LinkedHashMap<>();
                redelivery.put("max-redeliveries", route.redelivery().maxRedeliveries());
                redelivery.put("initial-delay", duration(route.redelivery().initialDelay()));
                redelivery.put("max-delay", duration(route.redelivery().maxDelay()));
                if (!route.redelivery().deadLetterImmediatelyOn().isEmpty()) {
                    redelivery.put("dead-letter-immediately-on", route.redelivery().deadLetterImmediatelyOn());
                }
                node.put("redelivery", redelivery);
            }
            if (route.deadLetter() != null) {
                node.put("dead-letter", endpoint(route.deadLetter()));
            }
            routes.add(node);
        }
        omb.put("routes", routes);
        return omb;
    }

    private static Map<String, Object> endpoint(EndpointDefinition e) {
        Map<String, Object> node = new LinkedHashMap<>();
        node.put("type", e.type().name().toLowerCase());
        putIfSet(node, "queue", e.queue());
        putIfSet(node, "topic", e.topic());
        putIfSet(node, "subscription", e.subscription());
        putIfSet(node, "exchange", e.exchange());
        putIfSet(node, "routing-key", e.routingKey());
        if (e.messageFormat() != null) {
            node.put("message-format", e.messageFormat().name().toLowerCase());
        }
        putIfSet(node, "connection", e.connection());
        putIfSet(node, "directory", e.directory());
        putIfSet(node, "file-name", e.fileName());
        if (e.afterRead() != null) {
            node.put("after-read", e.afterRead().name().toLowerCase());
        }
        if (e.stableFor() != null) {
            node.put("stable-for", duration(e.stableFor()));
        }
        if (e.retention() != null) {
            node.put("retention", duration(e.retention()));
        }
        if (e.doneRetention() != null) {
            node.put("done-retention", duration(e.doneRetention()));
        }
        if (Boolean.TRUE.equals(e.sessions())) {
            node.put("sessions", true);
        }
        return node;
    }

    /** The TLS block of a connection; defaults (enabled, host name verification) are left out. */
    private static void putTls(Map<String, Object> connection, TlsSettings tls) {
        if (tls == null) {
            return;
        }
        Map<String, Object> node = new LinkedHashMap<>();
        if (!tls.enabled()) {
            node.put("enabled", false);
        }
        putIfSet(node, "ca", tls.ca());
        putIfSet(node, "truststore", tls.truststore());
        putIfSet(node, "truststore-password", tls.truststorePassword());
        putIfSet(node, "certificate", tls.certificate());
        putIfSet(node, "private-key", tls.privateKey());
        putIfSet(node, "private-key-password", tls.privateKeyPassword());
        putIfSet(node, "keystore", tls.keystore());
        putIfSet(node, "keystore-password", tls.keystorePassword());
        if (!tls.verifyHostname()) {
            node.put("verify-hostname", false);
        }
        putIfSet(node, "cipher-suite", tls.cipherSuite());
        putIfSet(node, "peer-name", tls.peerName());
        connection.put("tls", node);
    }

    private static void putIfSet(Map<String, Object> node, String key, String value) {
        if (value != null && !value.isEmpty()) {
            node.put(key, value);
        }
    }

    /** Shortest exact form: 500ms, 30s, 5m, 2h, 30d. */
    public static String duration(Duration d) {
        Objects.requireNonNull(d);
        long ms = d.toMillis();
        if (ms % 86_400_000 == 0 && ms != 0) {
            return ms / 86_400_000 + "d";
        }
        if (ms % 3_600_000 == 0 && ms != 0) {
            return ms / 3_600_000 + "h";
        }
        if (ms % 60_000 == 0 && ms != 0) {
            return ms / 60_000 + "m";
        }
        if (ms % 1_000 == 0) {
            return ms / 1_000 + "s";
        }
        return ms + "ms";
    }
}
