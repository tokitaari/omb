package io.github.tokitaari.omb.config;

import java.util.Collection;
import java.util.regex.Pattern;

/** Rules shared by the named RabbitMQ and IBM MQ connections. */
public final class NamedConnections {

    /** The connection from the deployment settings, used by endpoints without a connection. */
    public static final String DEFAULT = "default";

    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,50}");

    private NamedConnections() {
    }

    /** The name of the RabbitMQ or IBM MQ connection the endpoint uses: its connection, otherwise {@value #DEFAULT}. */
    public static String nameOf(EndpointDefinition endpoint) {
        return EndpointDefinition.isBlank(endpoint.connection()) ? DEFAULT : endpoint.connection().trim();
    }

    /** Whether the endpoint uses the connection from the deployment settings. */
    public static boolean usesDefault(EndpointDefinition endpoint) {
        return DEFAULT.equals(nameOf(endpoint));
    }

    static void checkNames(String path, Collection<String> names, String deploymentSettings) {
        for (String name : names) {
            if (DEFAULT.equals(name)) {
                throw new IllegalArgumentException(path + ".default: the name 'default' is reserved for the connection"
                        + " from the deployment settings (" + deploymentSettings + ")");
            }
            if (!NAME.matcher(name).matches()) {
                throw new IllegalArgumentException(path + "." + name
                        + ": use only letters, digits, '-' and '_' (at most 50)");
            }
        }
    }
}
