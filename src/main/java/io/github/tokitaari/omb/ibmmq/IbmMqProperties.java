package io.github.tokitaari.omb.ibmmq;

import io.github.tokitaari.omb.config.TlsSettings;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Connection settings for the IBM MQ queue manager (client mode).
 *
 * @param queueManager queue manager name, for example {@code QM1}
 * @param channel      server-connection channel, for example {@code DEV.APP.SVRCONN}
 * @param connName     connection name list in MQ syntax, for example {@code mq-host(1414)}
 * @param user         user id for authentication; can be empty
 * @param password     password for authentication; can be empty
 * @param tls          TLS settings ({@code omb.ibmmq.tls}); {@code null} for an unencrypted connection
 */
@ConfigurationProperties(prefix = "omb.ibmmq")
public record IbmMqProperties(String queueManager, String channel, String connName, String user, String password,
        TlsSettings tls) {
}
