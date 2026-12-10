package io.github.tokitaari.omb.config;

/**
 * A named RabbitMQ broker, configured under {@code omb.rabbitmq.connections.<name>} and referenced by
 * RabbitMQ endpoints via {@code connection}. Endpoints without a connection use the broker from the
 * deployment settings ({@code spring.rabbitmq.*}), named {@code default}.
 *
 * @param host        broker host name
 * @param port        AMQP port, default 5672
 * @param virtualHost virtual host, default {@code /}
 * @param username    user name
 * @param password    password; a reference such as {@code ${OMB_RABBITMQ_PARTNER_PASSWORD}} to the Secret
 */
public record RabbitMqConnection(String host, Integer port, String virtualHost, String username, String password) {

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
    }

    @Override
    public String toString() {
        // Never print the password.
        return "RabbitMqConnection[" + username + "@" + host + ":" + port + virtualHost + "]";
    }
}
