package io.github.tokitaari.omb.tls;

import java.security.KeyStore;
import java.security.KeyStoreException;
import java.security.cert.X509Certificate;
import java.util.Collections;

import io.github.tokitaari.omb.bridge.MessagingConnections;
import io.github.tokitaari.omb.config.DefaultConnections;
import io.github.tokitaari.omb.config.TlsSettings;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.rabbitmq.autoconfigure.ConnectionFactoryCustomizer;
import org.springframework.boot.ssl.SslBundles;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;

/** TLS of the default RabbitMQ connection and the certificate expiry metric, also for HTTPS. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RabbitMqTlsProperties.class)
public class TlsConfiguration {

    private static final Logger LOG = LoggerFactory.getLogger(TlsConfiguration.class);

    @Bean
    TlsCertificateMetrics tlsCertificateMetrics(MeterRegistry meterRegistry, Environment environment,
            SslBundles bundles) throws KeyStoreException {
        TlsCertificateMetrics metrics = new TlsCertificateMetrics(meterRegistry);
        // The installer and the role omb_rhel set this bundle for HTTPS.
        String web = environment.getProperty("server.ssl.bundle", "");
        if (!web.isEmpty()) {
            KeyStore store = bundles.getBundle(web).getStores().getKeyStore();
            for (String alias : Collections.list(store.aliases())) {
                if (store.isKeyEntry(alias) && store.getCertificate(alias) instanceof X509Certificate certificate) {
                    metrics.registerWeb(certificate);
                }
            }
        }
        return metrics;
    }

    /** Applies {@code omb.rabbitmq.tls} to the RabbitMQ client of the default connection. */
    @Bean
    ConnectionFactoryCustomizer ombRabbitMqTls(RabbitMqTlsProperties properties, TlsCertificateMetrics metrics,
            Environment environment) {
        TlsSettings tls = properties.tls();
        if (!DefaultConnections.of(environment).rabbitMq()) {
            // The default connection is switched off: its certificates are never loaded or shown.
            return factory -> { };
        }
        metrics.register("rabbitmq", "default", tls);
        return factory -> {
            if (TlsSettings.on(tls)) {
                MessagingConnections.applyTls(factory, tls);
                LOG.info("Default RabbitMQ connection uses {}", tls);
            }
        };
    }
}
