package io.github.tokitaari.omb.configstore;

import java.util.List;

import com.github.difflib.DiffUtils;
import com.github.difflib.UnifiedDiffUtils;
import io.github.tokitaari.omb.bridge.MessagingConnections;
import io.github.tokitaari.omb.config.ActiveConfiguration;
import io.github.tokitaari.omb.config.ConfigCodec;
import io.github.tokitaari.omb.config.ConfigFormat;
import io.github.tokitaari.omb.config.ConfigRules;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.ui.AuditLog;

/**
 * Validates, applies, versions and restores the route configuration.
 *
 * <p>In file mode, you can export and validate the configuration, but the service refuses changes.
 * The configuration belongs to the files that it came from (Git, Helm values).
 */
public class ConfigService {

    /** The result of a validation; {@code diff} and {@code changes} compare with the active configuration. */
    public record Validation(boolean valid, List<String> errors, String diff, List<String> changes) {
    }

    /** A version that is now active. */
    public record Applied(long version, List<String> changes) {
    }

    private final ConfigSource source;
    private final ActiveConfiguration active;
    private final ConfigStore store;
    private final RouteManager routes;
    private final ConfigCodec codec;
    private final ConfigRules rules;
    private final AuditLog audit;
    private final ConnectionTester connections;
    private final MessagingConnections messagingConnections;

    public ConfigService(ConfigSource source, ActiveConfiguration active, ConfigStore store, RouteManager routes,
            ConfigCodec codec, ConfigRules rules, AuditLog audit, ConnectionTester connections,
            MessagingConnections messagingConnections) {
        this.connections = connections;
        this.messagingConnections = messagingConnections;
        this.source = source;
        this.active = active;
        this.store = store;
        this.routes = routes;
        this.codec = codec;
        this.rules = rules;
        this.audit = audit;
    }

    /** Where the configuration comes from: files or the database. */
    public ConfigSource source() {
        return source;
    }

    /** Whether the configuration can be changed at runtime (database mode). */
    public boolean editable() {
        return source == ConfigSource.DATABASE;
    }

    /** The active configuration; passwords that are not references are masked. */
    public String export(ConfigFormat format) {
        return codec.write(ConfigRules.maskPasswords(active.snapshot().raw()), format);
    }

    /** The version of the active configuration; 0 in file mode. */
    public long activeVersion() {
        return active.snapshot().version();
    }

    /** Reads and checks a configuration, and finds the route changes. Changes nothing. */
    public Validation validate(String text, ConfigFormat format) {
        ConfigCodec.Result read = codec.read(text, format);
        if (!read.valid()) {
            return new Validation(false, read.errors(), null, List.of());
        }
        List<String> errors = rules.check(read.config());
        OmbProperties current = active.snapshot().raw();
        return new Validation(errors.isEmpty(), errors, diff(current, read.config()),
                RouteChanges.between(current, read.config()).describe());
    }

    /**
     * Applies the configuration and stores it as a new version.
     *
     * @throws ConfigReadOnlyException in file mode
     * @throws ConfigInvalidException  if the configuration has errors
     * @throws ConfigApplyException    if a route did not start (nothing changed)
     */
    public synchronized Applied apply(String text, ConfigFormat format, String user, String comment) {
        return apply(text, format, user, comment, "config.apply");
    }

    /** Applies an earlier version again, as a new version. */
    public synchronized Applied restore(long version, String user) {
        ConfigStore.Version stored = store.find(version)
                .orElseThrow(() -> new ConfigVersionNotFoundException("version " + version + " does not exist"));
        return apply(stored.content(), ConfigFormat.YAML, user, "restore of version " + version, "config.restore");
    }

    private Applied apply(String text, ConfigFormat format, String user, String comment, String action) {
        if (!editable()) {
            throw new ConfigReadOnlyException("The configuration comes from files (omb.config.source=file);"
                    + " change the files and roll out, or switch to omb.config.source=database.");
        }
        Validation validation = validate(text, format);
        if (!validation.valid()) {
            throw new ConfigInvalidException(validation.errors());
        }
        OmbProperties raw = codec.read(text, format).config();
        OmbProperties resolved = rules.resolve(raw);
        ActiveConfiguration.Snapshot before = active.snapshot();
        if (validation.diff().isEmpty()) {
            return new Applied(before.version(), List.of());
        }
        RouteChanges changes;
        try {
            changes = routes.apply(before.resolved(), resolved);
        } catch (ConfigApplyException e) {
            retain(before.resolved());
            audit.record(user, action, null, null, false, e.getMessage());
            throw e;
        }
        long version;
        try {
            version = store.save(codec.write(raw, ConfigFormat.YAML), user, comment, validation.diff());
        } catch (RuntimeException e) {
            routes.apply(resolved, before.resolved());
            retain(before.resolved());
            audit.record(user, action, null, null, false, "storing the version failed: " + e.getMessage());
            throw e;
        }
        active.set(new ActiveConfiguration.Snapshot(raw, resolved, version));
        retain(resolved);
        audit.record(user, action, null, "version " + version, true,
                (comment == null || comment.isBlank() ? "" : comment + "; ") + String.join(", ", changes.describe()));
        return new Applied(version, changes.describe());
    }

    /** Closes the named RabbitMQ and IBM MQ connections that the running configuration no longer uses. */
    private void retain(OmbProperties running) {
        if (messagingConnections != null) {
            messagingConnections.retain(running);
        }
    }

    /**
     * Checks that the queues, exchanges and shares of the configuration can be reached.
     *
     * @throws ConfigInvalidException if the configuration has errors
     */
    public List<ConnectionTester.Check> testConnections(String text, ConfigFormat format, String user) {
        Validation validation = validate(text, format);
        if (!validation.valid()) {
            throw new ConfigInvalidException(validation.errors());
        }
        List<ConnectionTester.Check> checks = connections.test(rules.resolve(codec.read(text, format).config()));
        // The test connects to hosts named in the draft, from inside the cluster: record who did it.
        List<String> failed = checks.stream().filter(c -> !c.ok()).map(ConnectionTester.Check::endpoint).toList();
        audit.record(user, "config.test", null, null, failed.isEmpty(),
                checks.size() + (checks.size() == 1 ? " check, " : " checks, ") + failed.size() + " failed"
                        + (failed.isEmpty() ? "" : ": " + String.join(", ", failed)));
        return checks;
    }

    /** The stored versions, newest first. */
    public List<ConfigStore.VersionInfo> versions() {
        return store.list();
    }

    /** One stored version. */
    public ConfigStore.Version version(long version) {
        return store.find(version)
                .orElseThrow(() -> new ConfigVersionNotFoundException("version " + version + " does not exist"));
    }

    /** Unified diff of the canonical YAML of both configurations; empty if they are the same. */
    String diff(OmbProperties before, OmbProperties after) {
        List<String> old = codec.write(ConfigRules.maskPasswords(before), ConfigFormat.YAML).lines().toList();
        List<String> now = codec.write(ConfigRules.maskPasswords(after), ConfigFormat.YAML).lines().toList();
        return String.join("\n", UnifiedDiffUtils.generateUnifiedDiff("active", "new", old,
                DiffUtils.diff(old, now), 3));
    }
}
