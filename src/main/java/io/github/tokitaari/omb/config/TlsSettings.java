package io.github.tokitaari.omb.config;

/**
 * TLS for a RabbitMQ or IBM MQ connection ({@code tls} under the connection). A connection without
 * this block has no encryption. Usually the files come from a Kubernetes Secret, for example of
 * type {@code kubernetes.io/tls} with {@code ca.crt}, {@code tls.crt} and {@code tls.key}.
 *
 * @param enabled            whether the connection uses TLS; default {@code true} when the block is there
 * @param ca                 PEM file with the certificate authority (or authorities) to trust
 * @param truststore         PKCS12 file with the certificate authority to trust, in place of {@code ca}
 * @param truststorePassword password of the truststore; a reference such as {@code ${VAR}}
 * @param certificate        PEM file with the client certificate (chain), for mutual TLS
 * @param privateKey         PEM file with the private key of the client certificate
 * @param privateKeyPassword password of an encrypted private key; a reference such as {@code ${VAR}}
 * @param keystore           PKCS12 file with client certificate and key, in place of {@code certificate} and {@code privateKey}
 * @param keystorePassword   password of the keystore; a reference such as {@code ${VAR}}
 * @param verifyHostname     whether the host name must match the server certificate; default {@code true}
 * @param cipherSuite        IBM MQ only: the cipher suite that agrees with the CipherSpec of the channel, as Java name
 * @param peerName           IBM MQ only: distinguished name pattern that the certificate of the queue manager must match (SSLPEERNAME)
 */
public record TlsSettings(Boolean enabled, String ca, String truststore, String truststorePassword,
        String certificate, String privateKey, String privateKeyPassword, String keystore, String keystorePassword,
        Boolean verifyHostname, String cipherSuite, String peerName) {

    public TlsSettings {
        enabled = enabled == null || enabled;
        verifyHostname = verifyHostname == null || verifyHostname;
        truststorePassword = truststorePassword == null ? "" : truststorePassword;
        privateKeyPassword = privateKeyPassword == null ? "" : privateKeyPassword;
        keystorePassword = keystorePassword == null ? "" : keystorePassword;
        if (enabled) {
            boolean pemTrust = !EndpointDefinition.isBlank(ca);
            boolean storeTrust = !EndpointDefinition.isBlank(truststore);
            if (!pemTrust && !storeTrust) {
                throw new IllegalArgumentException(
                        "tls needs the certificate authority to trust: set ca (PEM file) or truststore (PKCS12 file)");
            }
            if (pemTrust && storeTrust) {
                throw new IllegalArgumentException("tls: set either ca or truststore, not both");
            }
            boolean hasCertificate = !EndpointDefinition.isBlank(certificate);
            boolean hasKey = !EndpointDefinition.isBlank(privateKey);
            if (hasCertificate != hasKey) {
                throw new IllegalArgumentException(
                        "tls: certificate and private-key belong together (client certificate for mutual TLS)");
            }
            if (hasCertificate && !EndpointDefinition.isBlank(keystore)) {
                throw new IllegalArgumentException("tls: set either certificate and private-key or keystore, not both");
            }
        }
    }

    /** Whether the connection presents a client certificate (mutual TLS). */
    public boolean mutual() {
        return !EndpointDefinition.isBlank(certificate) || !EndpointDefinition.isBlank(keystore);
    }

    /** Whether TLS is configured and switched on. */
    public static boolean on(TlsSettings tls) {
        return tls != null && tls.enabled();
    }

    /** The settings with the passwords replaced, for example resolved or masked. */
    public TlsSettings withPasswords(java.util.function.UnaryOperator<String> change) {
        return new TlsSettings(enabled, ca, truststore, change.apply(truststorePassword), certificate, privateKey,
                change.apply(privateKeyPassword), keystore, change.apply(keystorePassword), verifyHostname, cipherSuite,
                peerName);
    }

    @Override
    public String toString() {
        // Never print the passwords.
        if (!enabled) {
            return "tls off";
        }
        return "tls" + (mutual() ? " mutual" : "") + (verifyHostname ? "" : " without host name verification");
    }
}
