package io.github.tokitaari.omb.configstore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.tokitaari.omb.config.ConfigCodec;
import io.github.tokitaari.omb.config.ConfigFormat;
import io.github.tokitaari.omb.config.OmbProperties;

/**
 * Applies the forms of the configuration editor to the draft text. The draft must be valid. The
 * result is in canonical form, and comments in the text are lost.
 *
 * <p>The names of the form fields are their path below the route or connection, for example
 * {@code id}, {@code source.queue} or {@code redelivery.max-delay}. The editor leaves out empty fields.
 */
public class DraftEditor {

    /** The new draft text, or the unchanged draft and the errors. */
    public record Edit(String text, List<String> errors) {
    }

    private final ConfigCodec codec;

    public DraftEditor(ConfigCodec codec) {
        this.codec = codec;
    }

    /** Adds the route ({@code originalId} empty) or replaces the route {@code originalId} in place. */
    public Edit putRoute(String draft, ConfigFormat format, String originalId, Map<String, String> fields) {
        return change(draft, format, tree -> {
            List<Object> routes = routes(tree);
            Map<String, Object> route = nest(endpointFieldsOfTheirType(fields));
            int index = indexOf(routes, originalId);
            if (index < 0) {
                routes.add(route);
            } else {
                routes.set(index, route);
            }
        });
    }

    /** Removes the route with this id from the draft. */
    public Edit removeRoute(String draft, ConfigFormat format, String id) {
        return change(draft, format, tree -> {
            List<Object> routes = routes(tree);
            int index = indexOf(routes, id);
            if (index >= 0) {
                routes.remove(index);
            }
        });
    }

    /** Adds or replaces an SMB connection; the field {@code name} is its key under {@code omb.smb}. */
    public Edit putSmb(String draft, ConfigFormat format, String originalName, Map<String, String> fields) {
        return change(draft, format, tree -> {
            Map<String, Object> connection = nest(fields);
            Object name = connection.remove("name");
            Map<String, Object> smb = smb(tree);
            if (originalName != null && !originalName.isBlank()) {
                smb.remove(originalName);
            }
            smb.put(name == null ? "" : name.toString(), connection);
        });
    }

    /** Removes the SMB connection from the draft. Refused while a route uses it. */
    public Edit removeSmb(String draft, ConfigFormat format, String name) {
        return change(draft, format, tree -> smb(tree).remove(name));
    }

    /** Adds or replaces an SFTP connection; the field {@code name} is its key under {@code omb.sftp}. */
    public Edit putSftp(String draft, ConfigFormat format, String originalName, Map<String, String> fields) {
        return change(draft, format, tree -> {
            Map<String, Object> connection = nest(fields);
            Object name = connection.remove("name");
            Map<String, Object> sftp = sftp(tree);
            if (originalName != null && !originalName.isBlank()) {
                sftp.remove(originalName);
            }
            sftp.put(name == null ? "" : name.toString(), connection);
        });
    }

    /** Removes the SFTP connection from the draft. Refused while a route uses it. */
    public Edit removeSftp(String draft, ConfigFormat format, String name) {
        return change(draft, format, tree -> {
            sftp(tree).remove(name);
            if (sftp(tree).isEmpty()) {
                tree.remove("sftp");
            }
        });
    }

    /** The form fields of an SFTP connection in the draft. */
    public Map<String, String> sftpFields(String draft, ConfigFormat format, String name) {
        ConfigCodec.Result read = codec.read(draft, format);
        if (!read.valid() || !read.config().sftp().containsKey(name)) {
            return Map.of();
        }
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("name", name);
        fields.putAll(flatten(sftp(codec.tree(read.config())).get(name)));
        return fields;
    }

    /** Adds or replaces a Service Bus connection; the field {@code name} is its key under {@code omb.servicebus}. */
    public Edit putServiceBus(String draft, ConfigFormat format, String originalName, Map<String, String> fields) {
        return change(draft, format, tree -> {
            Map<String, Object> connection = nest(fields);
            Object name = connection.remove("name");
            Map<String, Object> servicebus = servicebus(tree);
            if (originalName != null && !originalName.isBlank()) {
                servicebus.remove(originalName);
            }
            servicebus.put(name == null ? "" : name.toString(), connection);
        });
    }

    /** Removes the Service Bus connection from the draft. Refused while a route uses it. */
    public Edit removeServiceBus(String draft, ConfigFormat format, String name) {
        return change(draft, format, tree -> {
            servicebus(tree).remove(name);
            if (servicebus(tree).isEmpty()) {
                tree.remove("servicebus");
            }
        });
    }

    /** Adds or replaces a RabbitMQ connection; the field {@code name} is its key under {@code omb.rabbitmq.connections}. */
    public Edit putRabbitMq(String draft, ConfigFormat format, String originalName, Map<String, String> fields) {
        return putNamed(draft, format, "rabbitmq", originalName, fields);
    }

    /** Removes the named RabbitMQ connection from the draft. Refused while a route uses it. */
    public Edit removeRabbitMq(String draft, ConfigFormat format, String name) {
        return removeNamed(draft, format, "rabbitmq", name);
    }

    /** The form fields of a named RabbitMQ connection in the draft. */
    public Map<String, String> rabbitMqFields(String draft, ConfigFormat format, String name) {
        return namedFields(draft, format, "rabbitmq", name);
    }

    /** Adds or replaces an IBM MQ connection; the field {@code name} is its key under {@code omb.ibmmq.connections}. */
    public Edit putIbmMq(String draft, ConfigFormat format, String originalName, Map<String, String> fields) {
        return putNamed(draft, format, "ibmmq", originalName, fields);
    }

    /** Removes the named IBM MQ connection from the draft. Refused while a route uses it. */
    public Edit removeIbmMq(String draft, ConfigFormat format, String name) {
        return removeNamed(draft, format, "ibmmq", name);
    }

    /** The form fields of a named IBM MQ connection in the draft. */
    public Map<String, String> ibmMqFields(String draft, ConfigFormat format, String name) {
        return namedFields(draft, format, "ibmmq", name);
    }

    private Edit putNamed(String draft, ConfigFormat format, String system, String originalName,
            Map<String, String> fields) {
        return change(draft, format, tree -> {
            Map<String, Object> connection = nest(tlsFields(fields));
            Object name = connection.remove("name");
            Map<String, Object> connections = connections(tree, system);
            if (originalName != null && !originalName.isBlank()) {
                connections.remove(originalName);
            }
            connections.put(name == null ? "" : name.toString(), connection);
        });
    }

    private Edit removeNamed(String draft, ConfigFormat format, String system, String name) {
        return change(draft, format, tree -> {
            connections(tree, system).remove(name);
            if (connections(tree, system).isEmpty()) {
                tree.remove(system);
            }
        });
    }

    private Map<String, String> namedFields(String draft, ConfigFormat format, String system, String name) {
        ConfigCodec.Result read = codec.read(draft, format);
        if (!read.valid()) {
            return Map.of();
        }
        Object connection = connections(codec.tree(read.config()), system).get(name);
        if (connection == null) {
            return Map.of();
        }
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("name", name);
        fields.putAll(flatten(connection));
        boolean tls = fields.keySet().stream().anyMatch(key -> key.startsWith("tls."));
        String enabled = fields.remove("tls.enabled");
        fields.put("tls", !tls ? "off" : "false".equals(enabled) ? "kept" : "on");
        fields.putIfAbsent("tls.verify-hostname", "true");
        return fields;
    }

    /**
     * The TLS part of a RabbitMQ or IBM MQ connection form. The field {@code tls} has three values:
     * {@code off} (no tls block, also if fields are filled), {@code on}, or {@code kept} (the
     * settings stay with {@code enabled: false}). The checkbox {@code tls.verify-hostname} sends
     * {@code true} when it is ticked, and nothing when it is clear. Without a {@code tls} field,
     * the editor uses the fields as they are.
     */
    static Map<String, String> tlsFields(Map<String, String> fields) {
        String mode = fields.get("tls");
        if (mode == null) {
            return fields;
        }
        Map<String, String> kept = new LinkedHashMap<>();
        fields.forEach((path, value) -> {
            if (!path.equals("tls") && !path.startsWith("tls.")) {
                kept.put(path, value);
            }
        });
        if ("off".equals(mode.trim())) {
            return kept;
        }
        if ("kept".equals(mode.trim())) {
            kept.put("tls.enabled", "false");
        }
        fields.forEach((path, value) -> {
            if (path.startsWith("tls.") && !path.equals("tls.verify-hostname") && !path.equals("tls.enabled")) {
                kept.put(path, value);
            }
        });
        if (!"true".equals(fields.getOrDefault("tls.verify-hostname", "").trim())) {
            kept.put("tls.verify-hostname", "false");
        }
        return kept;
    }

    /** The named connections of RabbitMQ or IBM MQ: {@code omb.<system>.connections}. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> connections(Map<String, Object> tree, String system) {
        Map<String, Object> settings = (Map<String, Object>) tree.computeIfAbsent(system, key -> new LinkedHashMap<>());
        return (Map<String, Object>) settings.computeIfAbsent("connections", key -> new LinkedHashMap<>());
    }

    /** The form fields of a Service Bus connection in the draft. */
    public Map<String, String> serviceBusFields(String draft, ConfigFormat format, String name) {
        ConfigCodec.Result read = codec.read(draft, format);
        if (!read.valid() || !read.config().servicebus().containsKey(name)) {
            return Map.of();
        }
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("name", name);
        fields.putAll(flatten(servicebus(codec.tree(read.config())).get(name)));
        return fields;
    }

    /** The form fields of a route of the draft; empty if the draft is invalid or has no such route. */
    public Map<String, String> routeFields(String draft, ConfigFormat format, String id) {
        ConfigCodec.Result read = codec.read(draft, format);
        if (!read.valid()) {
            return Map.of();
        }
        List<Object> routes = routes(codec.tree(read.config()));
        int index = indexOf(routes, id);
        return index < 0 ? Map.of() : flatten(routes.get(index));
    }

    /** The form fields of an SMB connection in the draft. */
    public Map<String, String> smbFields(String draft, ConfigFormat format, String name) {
        ConfigCodec.Result read = codec.read(draft, format);
        if (!read.valid() || !read.config().smb().containsKey(name)) {
            return Map.of();
        }
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("name", name);
        fields.putAll(flatten(smb(codec.tree(read.config())).get(name)));
        return fields;
    }

    private interface TreeChange {
        void apply(Map<String, Object> tree);
    }

    private Edit change(String draft, ConfigFormat format, TreeChange change) {
        ConfigCodec.Result read = codec.read(draft, format);
        if (!read.valid()) {
            List<String> errors = new ArrayList<>();
            errors.add("The text has errors; fix the text first, then use the form.");
            errors.addAll(read.errors());
            return new Edit(draft, errors);
        }
        Map<String, Object> tree = codec.tree(read.config());
        change.apply(tree);
        ConfigCodec.Result changed = codec.readTree(tree);
        if (!changed.valid()) {
            return new Edit(draft, changed.errors());
        }
        return new Edit(codec.write(changed.config(), format), List.of());
    }

    @SuppressWarnings("unchecked")
    private static List<Object> routes(Map<String, Object> tree) {
        return (List<Object>) tree.computeIfAbsent("routes", key -> new ArrayList<>());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> smb(Map<String, Object> tree) {
        return (Map<String, Object>) tree.computeIfAbsent("smb", key -> new LinkedHashMap<>());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> sftp(Map<String, Object> tree) {
        return (Map<String, Object>) tree.computeIfAbsent("sftp", key -> new LinkedHashMap<>());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> servicebus(Map<String, Object> tree) {
        return (Map<String, Object>) tree.computeIfAbsent("servicebus", key -> new LinkedHashMap<>());
    }

    private static int indexOf(List<Object> routes, String id) {
        if (id == null || id.isBlank()) {
            return -1;
        }
        for (int i = 0; i < routes.size(); i++) {
            if (routes.get(i) instanceof Map<?, ?> route && id.equals(route.get("id"))) {
                return i;
            }
        }
        return -1;
    }

    /** The settings each endpoint type has; the form sends all of them. */
    private static final Map<String, List<String>> ENDPOINT_SETTINGS = Map.of(
            "rabbitmq", List.of("type", "connection", "queue", "exchange", "routing-key", "retention"),
            "ibmmq", List.of("type", "connection", "queue", "message-format", "retention"),
            "smb", List.of("type", "connection", "directory", "file-name", "after-read", "stable-for", "done-retention", "retention"),
            "sftp", List.of("type", "connection", "directory", "file-name", "after-read", "stable-for", "done-retention", "retention"),
            "servicebus", List.of("type", "connection", "queue", "topic", "subscription", "sessions", "retention"));

    private static final List<String> ENDPOINTS = List.of("source", "target", "dead-letter");

    /** Leaves out endpoint fields that do not belong to the chosen type (and all of an endpoint without type). */
    static Map<String, String> endpointFieldsOfTheirType(Map<String, String> fields) {
        Map<String, String> kept = new LinkedHashMap<>();
        fields.forEach((path, value) -> {
            int dot = path.indexOf('.');
            String endpoint = dot < 0 ? null : path.substring(0, dot);
            if (endpoint == null || !ENDPOINTS.contains(endpoint)) {
                kept.put(path, value);
                return;
            }
            String type = fields.getOrDefault(endpoint + ".type", "").trim().toLowerCase();
            if (ENDPOINT_SETTINGS.getOrDefault(type, List.of()).contains(path.substring(dot + 1))) {
                kept.put(path, value);
            }
        });
        return kept;
    }

    /** {@code source.queue -> x} becomes {@code {source: {queue: x}}}; empty values are left out. */
    @SuppressWarnings("unchecked")
    static Map<String, Object> nest(Map<String, String> fields) {
        Map<String, Object> root = new LinkedHashMap<>();
        fields.forEach((path, value) -> {
            if (value == null || value.isBlank()) {
                return;
            }
            String[] parts = path.split("\\.");
            Map<String, Object> node = root;
            for (int i = 0; i < parts.length - 1; i++) {
                node = (Map<String, Object>) node.computeIfAbsent(parts[i], key -> new LinkedHashMap<>());
            }
            String key = parts[parts.length - 1];
            node.put(key, LIST_FIELDS.contains(key)
                    ? java.util.Arrays.stream(value.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList()
                    : value.trim());
        });
        return root;
    }

    /** Fields that hold a list, entered comma-separated in the forms. */
    private static final java.util.Set<String> LIST_FIELDS = java.util.Set.of("dead-letter-immediately-on");

    private static Map<String, String> flatten(Object node) {
        Map<String, String> fields = new LinkedHashMap<>();
        flatten("", node, fields);
        return fields;
    }

    private static void flatten(String prefix, Object node, Map<String, String> out) {
        if (node instanceof Map<?, ?> map) {
            map.forEach((key, value) -> flatten(prefix.isEmpty() ? key.toString() : prefix + "." + key, value, out));
        } else if (node instanceof List<?> list) {
            // A list of names (redelivery.dead-letter-immediately-on) is one field, comma-separated.
            out.put(prefix, String.join(", ", list.stream().map(String::valueOf).toList()));
        } else if (node != null) {
            out.put(prefix, node.toString());
        }
    }
}
