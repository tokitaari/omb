package io.github.tokitaari.omb.config;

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
 */
public record IbmMqConnection(String queueManager, String channel, String connName, String user, String password) {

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
    }

    @Override
    public String toString() {
        // Never print the password.
        return "IbmMqConnection[" + queueManager + " via " + channel + " at " + connName + "]";
    }
}
