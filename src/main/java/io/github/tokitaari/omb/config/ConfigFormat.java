package io.github.tokitaari.omb.config;

/** Text formats of the route configuration. */
public enum ConfigFormat {
    YAML, JSON;

    /** {@code yaml}, {@code yml} or {@code json}, case-insensitive. */
    public static ConfigFormat of(String name) {
        return switch (name == null ? "yaml" : name.toLowerCase()) {
            case "yaml", "yml" -> YAML;
            case "json" -> JSON;
            default -> throw new IllegalArgumentException("unknown format '" + name + "', use yaml or json");
        };
    }
}
