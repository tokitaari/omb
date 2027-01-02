package io.github.tokitaari.omb.configstore;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import io.github.tokitaari.omb.bridge.BridgeRoutesFactory;
import io.github.tokitaari.omb.bridge.MessagingConnections;
import io.github.tokitaari.omb.config.ActiveConfiguration;
import io.github.tokitaari.omb.config.ConfigCodec;
import io.github.tokitaari.omb.config.ConfigFormat;
import io.github.tokitaari.omb.config.ConfigRules;
import io.github.tokitaari.omb.config.ExpressionPolicy;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.config.PasswordVariables;
import io.github.tokitaari.omb.ui.AuditLog;
import org.apache.camel.CamelContext;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.ResourceLoader;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Where the route configuration comes from ({@code omb.config.source}) and the services that
 * change it at runtime.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({ConfigStoreProperties.class, OmbProperties.class})
public class ConfigStoreConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(ConfigStoreConfiguration.class);

    /** Static, because Spring needs it before it binds the first settings. */
    @Bean
    static PasswordVariables passwordVariables() {
        return new PasswordVariables();
    }

    @Bean
    ConfigCodec configCodec() {
        return new ConfigCodec();
    }

    @Bean
    ConfigRules configRules(Environment environment) {
        return new ConfigRules(environment);
    }

    @Bean
    ConfigStore configStore(JdbcTemplate jdbcTemplate) {
        return new ConfigStore(jdbcTemplate);
    }

    @Bean
    ActiveConfiguration activeConfiguration(ConfigStoreProperties settings, OmbProperties fromFiles,
            ConfigStore store, ConfigCodec codec, ConfigRules rules, ResourceLoader resources) throws IOException {
        if (settings.source() == ConfigSource.FILE) {
            check(rules.checkDefaultConnections(fromFiles), "the configuration files");
            List<String> expressions = ExpressionPolicy.check(fromFiles);
            if (settings.unrestrictedExpressions()) {
                expressions.forEach(error -> LOG.warn("omb.config.unrestricted-expressions=true allows {}", error));
            } else {
                check(expressions, "the route configuration");
            }
            return new ActiveConfiguration(new ActiveConfiguration.Snapshot(fromFiles, fromFiles, 0));
        }
        if (settings.unrestrictedExpressions()) {
            throw new IllegalStateException("omb.config.unrestricted-expressions is only allowed with"
                    + " omb.config.source=file: in database mode web UI admins edit the routes");
        }
        ConfigStore.Version version = store.active().orElse(null);
        if (version == null) {
            String seed = seed(settings.seedFile(), resources);
            ConfigCodec.Result read = codec.readSeed(seed);
            check(read.errors(), "the seed file " + settings.seedFile());
            // Checked before the store: a stored version that cannot run blocks each later start.
            check(rules.check(read.config()), "the seed file " + settings.seedFile());
            String content = codec.write(read.config(), ConfigFormat.YAML);
            long number = store.save(content, "system", settings.seedFile() == null
                    ? "initial empty configuration" : "initial configuration from " + settings.seedFile(), null);
            version = store.find(number).orElseThrow();
            LOG.info("Stored the initial route configuration as version {}", number);
        } else if (!fromFiles.routes().isEmpty()) {
            LOG.warn("omb.config.source=database: the {} route(s) in the configuration files are ignored;"
                    + " the database holds version {}", fromFiles.routes().size(), version.info().version());
        }
        ConfigCodec.Result read = codec.read(version.content(), ConfigFormat.YAML);
        check(read.errors(), "configuration version " + version.info().version());
        check(rules.check(read.config()), "configuration version " + version.info().version());
        LOG.info("Running route configuration version {}", version.info().version());
        return new ActiveConfiguration(new ActiveConfiguration.Snapshot(read.config(), rules.resolve(read.config()),
                version.info().version()));
    }

    @Bean
    DraftEditor draftEditor(ConfigCodec configCodec) {
        return new DraftEditor(configCodec);
    }

    @Bean
    ConnectionTester connectionTester(MessagingConnections messagingConnections) {
        return new ConnectionTester(messagingConnections);
    }

    @Bean
    RouteManager routeManager(CamelContext camelContext, BridgeRoutesFactory bridgeRoutesFactory) {
        return new RouteManager(camelContext, bridgeRoutesFactory);
    }

    @Bean
    ConfigService configService(ConfigStoreProperties settings, ActiveConfiguration activeConfiguration,
            ConfigStore configStore, RouteManager routeManager, ConfigCodec configCodec, ConfigRules configRules,
            AuditLog auditLog, ConnectionTester connectionTester, MessagingConnections messagingConnections) {
        return new ConfigService(settings.source(), activeConfiguration, configStore, routeManager, configCodec,
                configRules, auditLog, connectionTester, messagingConnections);
    }

    private static String seed(String location, ResourceLoader resources) throws IOException {
        if (location == null || location.isBlank()) {
            return "";
        }
        Resource resource = location.contains(":") && !location.matches("[A-Za-z]:\\\\.*")
                ? resources.getResource(location) : new FileSystemResource(location);
        try (InputStream in = resource.getInputStream()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void check(List<String> errors, String what) {
        if (!errors.isEmpty()) {
            throw new IllegalStateException("Cannot start with " + what + ": " + String.join("; ", errors));
        }
    }
}
