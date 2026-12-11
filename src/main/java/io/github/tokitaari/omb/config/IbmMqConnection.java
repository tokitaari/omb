package io.github.tokitaari.omb.config;

import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * A named IBM MQ queue manager (client mode), configured under {@code omb.ibmmq.connections.<name>} and
 * referenced by IBM MQ endpoints via {@code connection}. Endpoints without a connection use the queue
 * manager from the deployment settings ({@code omb.ibmmq.*}), named {@code default}.
 *
 * @param queueManager queue manager name, e.g. {@code QM2}
 * @param channel      server-connection channel, e.g. {@code DEV.APP.SVRCONN}
 * @param connName     connection name list in MQ syntax, e.g. {@code mq-host(1414)}
 * @param user         user id for authentication; may be empty
 * @param password     password; a reference such as {@code ${OMB_IBMMQ_CENTRAL_PASSWORD}} to the Secret
 * @param tls          TLS settings; {@code null} for an unencrypted connection
 */
public record IbmMqConnection(String queueManager, String channel, String connName, String user, String password,
        TlsSettings tls) {

    /** A connection without TLS. */
    public IbmMqConnection(String queueManager, String channel, String connName, String user, String password) {
        this(queueManager, channel, connName, user, password, null);
    }

    @ConstructorBinding
    public IbmMqConnection {
        if (EndpointDefinition.isBlank(queueManager)) {
            throw new IllegalArgumentException("ibmmq connection requires a queue-manager");
        }
        if (EndpointDefinition.isBlank(channel)) {
            throw new IllegalArgumentException("ibmmq connection requires a channel");
        }
        if (EndpointDefinition.isBlank(connName)) {
            throw new IllegalArgumentException("ibmmq connection requires a conn-name");
        }
        password = password == null ? "" : password;
        checkTls(tls);
    }

    /** IBM MQ switches TLS on through the cipher suite, so a TLS connection needs one. */
    public static void checkTls(TlsSettings tls) {
        if (TlsSettings.on(tls) && EndpointDefinition.isBlank(tls.cipherSuite())) {
            throw new IllegalArgumentException("ibmmq connection with tls requires tls.cipher-suite (the CipherSpec of"
                    + " the channel as Java name, e.g. TLS_AES_256_GCM_SHA384)");
        }
    }

    /** The connection with another password, e.g. resolved or masked; TLS passwords are changed alike. */
    public IbmMqConnection withPasswords(java.util.function.UnaryOperator<String> change) {
        return new IbmMqConnection(queueManager, channel, connName, user, change.apply(password),
                tls == null ? null : tls.withPasswords(change));
    }

    @Override
    public String toString() {
        // Never print the password.
        return "IbmMqConnection[" + queueManager + " via " + channel + " at " + connName
                + (TlsSettings.on(tls) ? ", " + tls : "") + "]";
    }
}
