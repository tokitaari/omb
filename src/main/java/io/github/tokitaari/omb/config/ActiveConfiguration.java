package io.github.tokitaari.omb.config;

import java.util.Objects;
import java.util.function.Supplier;

/**
 * The route configuration the bridge runs right now. It changes at runtime when an admin
 * applies a new version (database mode); readers call {@link #get()} each time instead of
 * keeping a copy.
 */
public class ActiveConfiguration implements Supplier<OmbProperties> {

    /**
     * @param raw      the configuration as written, with password references such as {@code ${VAR}}
     * @param resolved the configuration with password references replaced by their values
     * @param version  the stored version, or 0 when the configuration comes from files
     */
    public record Snapshot(OmbProperties raw, OmbProperties resolved, long version) {

        public Snapshot {
            Objects.requireNonNull(raw);
            Objects.requireNonNull(resolved);
        }
    }

    private volatile Snapshot snapshot;

    public ActiveConfiguration(Snapshot initial) {
        this.snapshot = Objects.requireNonNull(initial);
    }

    /** The resolved configuration, ready to build routes and connections. */
    @Override
    public OmbProperties get() {
        return snapshot.resolved();
    }

    /** The configuration that the routes use now. */
    public Snapshot snapshot() {
        return snapshot;
    }

    /** Replaces the active configuration after the routes changed. */
    public void set(Snapshot snapshot) {
        this.snapshot = Objects.requireNonNull(snapshot);
    }
}
