package io.github.tokitaari.omb.config;

import org.springframework.boot.context.properties.bind.ConstructorBinding;

/**
 * A named IBM MQ queue manager (client mode), configured under {@code omb.ibmmq.connections.<name>}.
 * IBM MQ endpoints refer to it with {@code connection}. Endpoints without a connection use the queue
 * manager from the deployment settings ({@code omb.ibmmq.*}), named {@code default}.
 *
 * @param queueManager queue manager name, for example {@code QM2}
 * @param channel      server-connection channel, for example {@code DEV.APP.SVRCONN}
 * @param connName     connection name list in MQ syntax, for example {@code mq-host(1414)}
 * @param user         user id for authentication; can be empty
 * @param password     password; a reference such as {@code ${OMB_IBMMQ_CENTRAL_PASSWORD}} to the Secret
 * @param tls          TLS settings; {@code null} for a connection without encryption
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
                    + " the channel as Java name, for example TLS_AES_256_GCM_SHA384)");
        }
    }

    /** The connection with another password, for example resolved or masked. TLS passwords change the same way. */
    public IbmMqConnection withPasswords(java.util.function.UnaryOperator<String> change) {
        return new IbmMqConnection(queueManager, channel, connName, user, change.apply(password),
                tls == null ? null : tls.withPasswords(change));
    }

    @Override
    public String toString() {
        // Never print the password.
        return "IbmMqConnection[" + queueManager + " channel " + channel + " at " + connName
                + (TlsSettings.on(tls) ? ", " + tls : "") + "]";
    }
}
