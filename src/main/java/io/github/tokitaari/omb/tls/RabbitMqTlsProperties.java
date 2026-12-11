package io.github.tokitaari.omb.tls;

import io.github.tokitaari.omb.config.TlsSettings;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * TLS of the default RabbitMQ connection ({@code omb.rabbitmq.tls}), the broker of the deployment
 * settings {@code spring.rabbitmq.*}. Named connections have their own {@code tls}.
 *
 * @param tls TLS settings; {@code null} for an unencrypted connection
 */
@ConfigurationProperties(prefix = "omb.rabbitmq")
public record RabbitMqTlsProperties(TlsSettings tls) {

    public RabbitMqTlsProperties {
        if (tls != null && (tls.cipherSuite() != null || tls.peerName() != null)) {
            throw new IllegalArgumentException("omb.rabbitmq.tls: cipher-suite and peer-name are IBM MQ settings");
        }
    }
}
