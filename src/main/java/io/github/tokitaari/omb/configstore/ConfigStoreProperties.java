package io.github.tokitaari.omb.configstore;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Settings under {@code omb.config}.
 *
 * @param source   {@code file} (default) or {@code database}
 * @param seedFile in database mode, the file whose {@code omb.routes} and {@code omb.smb} become
 *                 version 1 when the database has no configuration. For example
 *                 {@code file:/config/application.yml}. Without it, the first version is empty
 * @param unrestrictedExpressions file mode only: allow route expressions that use more than message data
 *                 (environment, beans, reflection); off by default, see {@link io.github.tokitaari.omb.config.ExpressionPolicy}
 */
@ConfigurationProperties(prefix = "omb.config")
public record ConfigStoreProperties(ConfigSource source, String seedFile, boolean unrestrictedExpressions) {

    public ConfigStoreProperties {
        source = source == null ? ConfigSource.FILE : source;
    }
}
