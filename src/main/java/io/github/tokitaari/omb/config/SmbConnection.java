package io.github.tokitaari.omb.config;

/**
 * A named SMB (Samba / Windows) share, configured under {@code omb.smb.<name>}. SMB endpoints refer
 * to it with {@code connection}.
 *
 * @param host     server host name
 * @param port     SMB port, default 445
 * @param share    share name
 * @param username user name
 * @param password password; give it with an environment variable or secret, not in plain configuration
 * @param domain   optional Windows domain
 */
public record SmbConnection(String host, Integer port, String share, String username, String password, String domain) {

    public SmbConnection {
        if (EndpointDefinition.isBlank(host)) {
            throw new IllegalArgumentException("smb connection requires a host");
        }
        if (EndpointDefinition.isBlank(share)) {
            throw new IllegalArgumentException("smb connection requires a share");
        }
        if (EndpointDefinition.isBlank(username)) {
            throw new IllegalArgumentException("smb connection requires a username");
        }
        port = port == null ? 445 : port;
        password = password == null ? "" : password;
    }

    @Override
    public String toString() {
        // Never print the password.
        return "SmbConnection[" + username + "@" + host + ":" + port + "/" + share + "]";
    }
}
