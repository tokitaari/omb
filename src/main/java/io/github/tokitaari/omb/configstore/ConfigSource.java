package io.github.tokitaari.omb.configstore;

/** Where the route configuration comes from. */
public enum ConfigSource {
    /** Configuration files (Git, Helm values); read-only at runtime. */
    FILE,
    /** Versions stored in PostgreSQL; admins edit them at runtime. */
    DATABASE
}
