package io.github.tokitaari.omb.tls;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.Socket;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import javax.net.ssl.TrustManagerFactory;

import io.github.tokitaari.omb.config.TlsSettings;
import org.springframework.boot.ssl.pem.PemContent;

/**
 * Builds SSL contexts from {@link TlsSettings}. The trusted certificate authority comes from a PEM
 * file or a PKCS12 truststore. For mutual TLS, the client certificate and key come from PEM files or
 * a PKCS12 keystore. Errors name the setting and the file, never a password.
 */
public final class TlsContexts {

    /** The certificates of a connection's TLS settings, for the expiry metric. */
    public record Certificates(List<X509Certificate> trusted, List<X509Certificate> client) {
    }

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(TlsContexts.class);

    private TlsContexts() {
    }

    /** An SSL context (TLS 1.2 and 1.3) that trusts the configured authority and presents the client certificate, if any. */
    public static SSLContext sslContext(TlsSettings tls) {
        if (!tls.verifyHostname()) {
            LOG.warn("TLS with verify-hostname: false: any certificate of the trusted CA is accepted, whatever host"
                    + " it names. Use it only while the server certificate lacks the host name.");
        }
        try {
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(trustStore(tls));
            KeyManagerFactory keys = null;
            KeyStore keyStore = keyStore(tls);
            if (keyStore != null) {
                keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
                keys.init(keyStore, keyPassword(tls));
            }
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keys == null ? null : keys.getKeyManagers(), trust.getTrustManagers(), null);
            return context;
        } catch (GeneralSecurityException e) {
            throw new TlsException("tls: cannot build the SSL context: " + e.getMessage(), e);
        }
    }

    /**
     * A socket factory over {@link #sslContext(TlsSettings)} that checks the host name of the server
     * certificate when {@code verify-hostname} is on. Used for IBM MQ, whose client does not check
     * host names itself.
     */
    public static SSLSocketFactory socketFactory(TlsSettings tls) {
        SSLSocketFactory factory = sslContext(tls).getSocketFactory();
        return tls.verifyHostname() ? new HostnameVerifyingSocketFactory(factory) : factory;
    }

    /** The trusted and client certificates the settings load. */
    public static Certificates certificates(TlsSettings tls) {
        try {
            List<X509Certificate> trusted = new ArrayList<>();
            KeyStore trust = trustStore(tls);
            for (String alias : Collections.list(trust.aliases())) {
                if (trust.getCertificate(alias) instanceof X509Certificate certificate) {
                    trusted.add(certificate);
                }
            }
            List<X509Certificate> client = new ArrayList<>();
            KeyStore keys = keyStore(tls);
            if (keys != null) {
                for (String alias : Collections.list(keys.aliases())) {
                    Certificate[] chain = keys.getCertificateChain(alias);
                    if (chain != null && chain.length > 0 && chain[0] instanceof X509Certificate leaf) {
                        client.add(leaf);
                    }
                }
            }
            return new Certificates(trusted, client);
        } catch (GeneralSecurityException e) {
            throw new TlsException("tls: cannot read the certificates: " + e.getMessage(), e);
        }
    }

    private static KeyStore trustStore(TlsSettings tls) throws GeneralSecurityException {
        if (!isBlank(tls.truststore())) {
            return pkcs12("truststore", tls.truststore(), tls.truststorePassword());
        }
        List<X509Certificate> certificates = pem("ca", tls.ca()).getCertificates();
        if (certificates.isEmpty()) {
            throw new TlsException("tls.ca: " + tls.ca() + " contains no PEM certificate");
        }
        KeyStore store = emptyStore();
        for (int i = 0; i < certificates.size(); i++) {
            store.setCertificateEntry("ca-" + i, certificates.get(i));
        }
        return store;
    }

    private static KeyStore keyStore(TlsSettings tls) throws GeneralSecurityException {
        if (!isBlank(tls.keystore())) {
            return pkcs12("keystore", tls.keystore(), tls.keystorePassword());
        }
        if (isBlank(tls.certificate())) {
            return null;
        }
        List<X509Certificate> chain = pem("certificate", tls.certificate()).getCertificates();
        if (chain.isEmpty()) {
            throw new TlsException("tls.certificate: " + tls.certificate() + " contains no PEM certificate");
        }
        PrivateKey key;
        try {
            PemContent content = pem("private-key", tls.privateKey());
            key = tls.privateKeyPassword().isEmpty() ? content.getPrivateKey() : content.getPrivateKey(tls.privateKeyPassword());
        } catch (TlsException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new TlsException("tls.private-key: cannot read the key in " + tls.privateKey()
                    + (tls.privateKeyPassword().isEmpty() ? " (encrypted keys need private-key-password)"
                            : " (wrong private-key-password?)"), e);
        }
        if (key == null) {
            throw new TlsException("tls.private-key: " + tls.privateKey() + " contains no PEM private key");
        }
        KeyStore store = emptyStore();
        store.setKeyEntry("client", key, keyPassword(tls), chain.toArray(Certificate[]::new));
        return store;
    }

    /** The password of the key entries: the keystore password, or none for keys from PEM files. */
    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    private static char[] keyPassword(TlsSettings tls) {
        return isBlank(tls.keystore()) ? new char[0] : tls.keystorePassword().toCharArray();
    }

    private static KeyStore emptyStore() throws GeneralSecurityException {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try {
            store.load(null, null);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        return store;
    }

    private static KeyStore pkcs12(String setting, String file, String password) throws GeneralSecurityException {
        byte[] content = read(setting, file);
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = new java.io.ByteArrayInputStream(content)) {
            store.load(in, password.toCharArray());
            return store;
        } catch (IOException e) {
            throw new TlsException("tls." + setting + ": cannot open " + file + " (wrong " + setting
                    + "-password or not a PKCS12 file)", e);
        }
    }

    private static PemContent pem(String setting, String file) {
        String text = new String(read(setting, file), java.nio.charset.StandardCharsets.US_ASCII);
        if (!PemContent.isPresentInText(text)) {
            throw new TlsException("tls." + setting + ": " + file + " contains no PEM "
                    + ("private-key".equals(setting) ? "private key" : "certificate"));
        }
        try {
            return PemContent.of(text);
        } catch (RuntimeException e) {
            throw new TlsException("tls." + setting + ": " + file + " is not a valid PEM file: " + e.getMessage(), e);
        }
    }

    private static byte[] read(String setting, String file) {
        try {
            return Files.readAllBytes(Path.of(file));
        } catch (NoSuchFileException e) {
            throw new TlsException("tls." + setting + ": cannot read " + file + " (file not found)", e);
        } catch (AccessDeniedException e) {
            throw new TlsException("tls." + setting + ": cannot read " + file + " (permission denied)", e);
        } catch (IOException e) {
            throw new TlsException("tls." + setting + ": cannot read " + file + " (" + e.getMessage() + ")", e);
        }
    }

    /** Switches on host name verification (as for HTTPS) on every socket it creates. */
    static final class HostnameVerifyingSocketFactory extends SSLSocketFactory {

        private final SSLSocketFactory delegate;

        HostnameVerifyingSocketFactory(SSLSocketFactory delegate) {
            this.delegate = delegate;
        }

        private static Socket verify(Socket socket) {
            if (socket instanceof SSLSocket ssl) {
                SSLParameters parameters = ssl.getSSLParameters();
                parameters.setEndpointIdentificationAlgorithm("HTTPS");
                ssl.setSSLParameters(parameters);
            }
            return socket;
        }

        @Override
        public String[] getDefaultCipherSuites() {
            return delegate.getDefaultCipherSuites();
        }

        @Override
        public String[] getSupportedCipherSuites() {
            return delegate.getSupportedCipherSuites();
        }

        @Override
        public Socket createSocket() throws IOException {
            return verify(delegate.createSocket());
        }

        @Override
        public Socket createSocket(Socket socket, String host, int port, boolean autoClose) throws IOException {
            return verify(delegate.createSocket(socket, host, port, autoClose));
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            // Unconnected first, so that verification is on before the handshake can start.
            return connect(host, port, null, 0);
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress localHost, int localPort) throws IOException {
            return connect(host, port, localHost, localPort);
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return verify(delegate.createSocket(host, port));
        }

        @Override
        public Socket createSocket(InetAddress address, int port, InetAddress localAddress, int localPort) throws IOException {
            return verify(delegate.createSocket(address, port, localAddress, localPort));
        }

        private Socket connect(String host, int port, InetAddress localHost, int localPort) throws IOException {
            Socket plain = new Socket();
            if (localHost != null) {
                plain.bind(new java.net.InetSocketAddress(localHost, localPort));
            }
            plain.connect(new java.net.InetSocketAddress(host, port));
            return verify(delegate.createSocket(plain, host, port, true));
        }
    }
}
