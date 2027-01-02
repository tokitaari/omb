package io.github.tokitaari.omb.bridge;

import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.SftpConnection;
import io.github.tokitaari.omb.config.SftpPaths;
import io.github.tokitaari.omb.files.SftpHostKeyCheck;
import org.apache.camel.CamelContext;

/** Builds the Camel URI of an SFTP endpoint. */
final class SftpUri {

    /** The signature algorithms for the private key of the user. */
    private static final String USER_KEY_ALGORITHMS = "ssh-ed25519,rsa-sha2-512,rsa-sha2-256,"
            + "ecdsa-sha2-nistp256,ecdsa-sha2-nistp384,ecdsa-sha2-nistp521";

    private SftpUri() {
    }

    /** The URI without the settings that are only for a source or a target. */
    static String of(SftpConnection connection, EndpointDefinition endpoint, CamelContext camel) {
        SftpHostKeyCheck check = new SftpHostKeyCheck(connection);
        // The name depends on the server and its keys. Thus a changed host-key gives a new endpoint.
        String checkName = "ombSftpHostKey-" + Integer.toHexString((connection.host() + connection.port()
                + connection.hostKey()).hashCode());
        if (camel.getRegistry().lookupByName(checkName) == null) {
            camel.getRegistry().bind(checkName, check);
        }
        StringBuilder uri = new StringBuilder("mina-sftp:").append(host(connection.host())).append(':')
                .append(connection.port()).append('/').append(path(SftpPaths.normalize(endpoint.directory())))
                .append("?username=").append(raw(connection.username()))
                .append("&serverKeyVerifier=#").append(checkName)
                .append("&serverHostKeys=").append(String.join(",", check.algorithms()))
                // Each command has the full path, so a broken connection cannot leave a wrong directory.
                .append("&stepwise=false")
                // Finds a server that does not answer any more after 45 s.
                .append("&serverAliveInterval=15000&serverAliveCountMax=3");
        if (!connection.password().isEmpty()) {
            uri.append("&password=").append(raw(connection.password()));
        }
        if (connection.privateKey() != null && !connection.privateKey().isBlank()) {
            uri.append("&privateKeyFile=").append(raw(connection.privateKey()))
                    // Without this, serverHostKeys also limits the key of the user.
                    .append("&publicKeyAcceptedAlgorithms=").append(USER_KEY_ALGORITHMS);
            if (!connection.privateKeyPassword().isEmpty()) {
                uri.append("&privateKeyPassphrase=").append(raw(connection.privateKeyPassword()));
            }
        }
        return uri.toString();
    }

    /** The host in a URI: an IPv6 address needs brackets, or its colons look like the start of the port. */
    private static String host(String host) {
        return host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
    }

    /** The path in a URI: each ASCII character that a URI path cannot have is encoded. */
    private static String path(String directory) {
        StringBuilder path = new StringBuilder();
        directory.chars().forEach(c -> {
            boolean allowed = c > 127 || Character.isLetterOrDigit(c) || "/-._~!$&'()*+,;=:@".indexOf(c) >= 0;
            path.append(allowed ? String.valueOf((char) c) : "%%%02X".formatted(c));
        });
        return path.toString();
    }

    /** A value that Camel does not decode. Camel looks for the end of the value, so the value must not have it. */
    static String raw(String value) {
        if (!value.contains(")&") && !value.endsWith(")")) {
            return "RAW(" + value + ")";
        }
        if (!value.contains("}&") && !value.endsWith("}")) {
            return "RAW{" + value + "}";
        }
        throw new IllegalArgumentException("a user name, password or file name has a combination of ) } and & that"
                + " the bridge cannot use. Change the password");
    }
}
