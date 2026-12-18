package io.github.tokitaari.omb.config;

import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * A named RabbitMQ broker, configured under {@code omb.rabbitmq.connections.<name>}. RabbitMQ
 * endpoints refer to it with {@code connection}. Endpoints without a connection use the broker from
 * the deployment settings ({@code spring.rabbitmq.*}), named {@code default}.
 *
 * @param host        broker host name
 * @param port        AMQP port, default 5672
 * @param virtualHost virtual host, default {@code /}
 * @param username    user name
 * @param password    password; a reference such as {@code ${OMB_RABBITMQ_PARTNER_PASSWORD}} to the Secret
 * @param tls         TLS settings; {@code null} for a connection without encryption
 */
public record RabbitMqConnection(String host, Integer port, String virtualHost, String username, String password,
        TlsSettings tls) {

    /** A connection without TLS. */
    public RabbitMqConnection(String host, Integer port, String virtualHost, String username, String password) {
        this(host, port, virtualHost, username, password, null);
    }

    @ConstructorBinding
    public RabbitMqConnection {
        if (EndpointDefinition.isBlank(host)) {
            throw new IllegalArgumentException("rabbitmq connection requires a host");
        }
        if (EndpointDefinition.isBlank(username)) {
            throw new IllegalArgumentException("rabbitmq connection requires a username");
        }
        port = port == null ? 5672 : port;
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("rabbitmq port must be between 1 and 65535");
        }
        virtualHost = EndpointDefinition.isBlank(virtualHost) ? "/" : virtualHost;
        password = password == null ? "" : password;
        if (tls != null && (!EndpointDefinition.isBlank(tls.cipherSuite()) || !EndpointDefinition.isBlank(tls.peerName()))) {
            throw new IllegalArgumentException("rabbitmq connection: tls.cipher-suite and tls.peer-name are IBM MQ settings");
        }
    }

    /** The connection with another password, for example resolved or masked. TLS passwords change the same way. */
    public RabbitMqConnection withPasswords(java.util.function.UnaryOperator<String> change) {
        return new RabbitMqConnection(host, port, virtualHost, username, change.apply(password),
                tls == null ? null : tls.withPasswords(change));
    }

    @Override
    public String toString() {
        // Never print the password.
        return "RabbitMqConnection[" + username + "@" + host + ":" + port + virtualHost
                + (TlsSettings.on(tls) ? ", " + tls : "") + "]";
    }
}
