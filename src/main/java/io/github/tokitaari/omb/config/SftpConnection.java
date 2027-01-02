package io.github.tokitaari.omb.config;

import java.util.List;
import java.util.function.UnaryOperator;
import java.util.regex.Pattern;

/**
 * A named SFTP server, configured under {@code omb.sftp.<name>}. SFTP endpoints refer to it with
 * {@code connection}. The bridge signs in with a private key, a password, or the two of them.
 *
 * @param host               server host name
 * @param port               SSH port, default 22
 * @param username           user name
 * @param password           password; a reference such as {@code ${OMB_SFTP_PARTNER_PASSWORD}} to the Secret
 * @param privateKey         file with the private key (OpenSSH or PEM format)
 * @param privateKeyPassword password of an encrypted private key; a reference to the Secret
 * @param hostKey            public key of the server, for example {@code ssh-ed25519 AAAA...}. More than one
 *                           key has a comma or a line break between the keys. The bridge refuses a server
 *                           with another key
 */
public record SftpConnection(String host, Integer port, String username, String password, String privateKey,
        String privateKeyPassword, String hostKey) {

    public SftpConnection {
        if (EndpointDefinition.isBlank(host)) {
            throw new IllegalArgumentException("sftp connection requires a host");
        }
        if (EndpointDefinition.isBlank(username)) {
            throw new IllegalArgumentException("sftp connection requires a username");
        }
        port = port == null ? 22 : port;
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("sftp port must be between 1 and 65535");
        }
        password = password == null ? "" : password;
        privateKeyPassword = privateKeyPassword == null ? "" : privateKeyPassword;
        if (password.isEmpty() && EndpointDefinition.isBlank(privateKey)) {
            throw new IllegalArgumentException("sftp connection requires a password or a private-key");
        }
        if (!privateKeyPassword.isEmpty() && EndpointDefinition.isBlank(privateKey)) {
            throw new IllegalArgumentException("private-key-password applies only with a private-key");
        }
        if (EndpointDefinition.isBlank(hostKey)) {
            throw new IllegalArgumentException("sftp connection requires a host-key, the public key of the server."
                    + " Get it from the operator of the server");
        }
        hostKey = hostKey.trim();
        SftpHostKeys.parse(hostKey);
    }

    /** The public keys that the server can have. */
    public List<SftpHostKeys.HostKey> hostKeys() {
        return SftpHostKeys.parse(hostKey);
    }

    /** Text in a value that Camel replaces or reads as a reference, also in {@code RAW(...)}. */
    private static final Pattern CAMEL_REFERENCE = Pattern.compile("\\{\\{|\\$simple\\{|^#[A-Za-z]+[:(]|^#autowired$");

    /**
     * Camel gets these values in a URI, and it cannot take each text there. The route and the connection test
     * do this check, so the two give the same result.
     *
     * @throws IllegalArgumentException with the name of the setting, never with its value
     */
    public void checkCredentials() {
        checkValue("username", username);
        checkValue("password", password);
        checkValue("private-key", privateKey);
        checkValue("private-key-password", privateKeyPassword);
    }

    private static void checkValue(String setting, String value) {
        if (value == null) {
            return;
        }
        if (CAMEL_REFERENCE.matcher(value).find()) {
            throw new IllegalArgumentException("the sftp " + setting + " contains {{ or $simple{, or it starts with"
                    + " a reference such as #bean:. The bridge cannot use such a value. Change it");
        }
        if ((value.contains(")&") || value.endsWith(")")) && (value.contains("}&") || value.endsWith("}"))) {
            throw new IllegalArgumentException("the sftp " + setting + " has a combination of ) } and & that"
                    + " the bridge cannot use. Change it");
        }
    }

    /** The connection with other passwords, for example resolved or masked. */
    public SftpConnection withPasswords(UnaryOperator<String> change) {
        return new SftpConnection(host, port, username, change.apply(password), privateKey,
                change.apply(privateKeyPassword), hostKey);
    }

    @Override
    public String toString() {
        // Never print the passwords.
        return "SftpConnection[" + username + "@" + host + ":" + port + "]";
    }
}
