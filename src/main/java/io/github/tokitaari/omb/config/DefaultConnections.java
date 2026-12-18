package io.github.tokitaari.omb.config;

import org.springframework.core.env.Environment;

/**
 * Whether the RabbitMQ and IBM MQ connections of the deployment settings ({@value NamedConnections#DEFAULT}) are
 * switched on: {@code omb.rabbitmq.enabled} and {@code omb.ibmmq.enabled}, both {@code true} unless set. A bridge
 * that only uses SMB shares, Service Bus or named connections switches them off, so it needs no such broker.
 *
 * @param rabbitMq whether the default RabbitMQ connection ({@code spring.rabbitmq.*}) is used
 * @param ibmMq    whether the default IBM MQ connection ({@code omb.ibmmq.*}) is used
 */
public record DefaultConnections(boolean rabbitMq, boolean ibmMq) {

    public static final String RABBITMQ_ENABLED = "omb.rabbitmq.enabled";
    public static final String IBMMQ_ENABLED = "omb.ibmmq.enabled";

    /** Both default connections switched on, as before these settings existed. */
    public static final DefaultConnections ON = new DefaultConnections(true, true);

    /** Reads from the environment which default connections are on. */
    public static DefaultConnections of(Environment environment) {
        return new DefaultConnections(environment.getProperty(RABBITMQ_ENABLED, Boolean.class, true),
                environment.getProperty(IBMMQ_ENABLED, Boolean.class, true));
    }

    /** Whether the endpoint can use its connection: always, if it is not a default connection that is off. */
    public boolean allows(EndpointDefinition endpoint) {
        return problem(endpoint) == null;
    }

    /** Why the endpoint cannot use its connection, or null if it can. */
    public String problem(EndpointDefinition endpoint) {
        if (endpoint == null || !NamedConnections.usesDefault(endpoint)) {
            return null;
        }
        if (endpoint.type() == EndpointType.RABBITMQ && !rabbitMq) {
            return switchedOff("RabbitMQ", RABBITMQ_ENABLED, "omb.rabbitmq.connections");
        }
        if (endpoint.type() == EndpointType.IBMMQ && !ibmMq) {
            return switchedOff("IBM MQ", IBMMQ_ENABLED, "omb.ibmmq.connections");
        }
        return null;
    }

    private static String switchedOff(String system, String property, String connections) {
        return "uses the default " + system + " connection, which is switched off (" + property
                + "=false); name a connection under " + connections;
    }
}
