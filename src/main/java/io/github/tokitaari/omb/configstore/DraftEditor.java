package io.github.tokitaari.omb.configstore;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.tokitaari.omb.config.ConfigCodec;
import io.github.tokitaari.omb.config.ConfigFormat;
import io.github.tokitaari.omb.config.OmbProperties;

/**
 * Applies the forms of the configuration editor to the draft text. The draft must be valid; the
 * result is written in canonical form (comments in the text are not kept).
 *
 * <p>Form fields are named by their path below the route or connection, e.g. {@code id},
 * {@code source.queue} or {@code redelivery.max-delay}; empty fields are left out.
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

    public Edit removeSmb(String draft, ConfigFormat format, String name) {
        return change(draft, format, tree -> smb(tree).remove(name));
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

    public Edit removeServiceBus(String draft, ConfigFormat format, String name) {
        return change(draft, format, tree -> {
            servicebus(tree).remove(name);
            if (servicebus(tree).isEmpty()) {
                tree.remove("servicebus");
            }
        });
    }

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
            "rabbitmq", List.of("type", "queue", "exchange", "routing-key", "retention"),
            "ibmmq", List.of("type", "queue", "message-format", "retention"),
            "smb", List.of("type", "connection", "directory", "file-name", "after-read", "stable-for", "retention"),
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
            node.put(parts[parts.length - 1], value.trim());
        });
        return root;
    }

    private static Map<String, String> flatten(Object node) {
        Map<String, String> fields = new LinkedHashMap<>();
        flatten("", node, fields);
        return fields;
    }

    private static void flatten(String prefix, Object node, Map<String, String> out) {
        if (node instanceof Map<?, ?> map) {
            map.forEach((key, value) -> flatten(prefix.isEmpty() ? key.toString() : prefix + "." + key, value, out));
        } else if (node != null) {
            out.put(prefix, node.toString());
        }
    }
}
