package io.github.tokitaari.omb.support;

import java.io.IOException;
import java.io.OutputStream;
import java.io.StringWriter;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.openssl.jcajce.JcaPKCS8Generator;
import org.bouncycastle.openssl.jcajce.JceOpenSSLPKCS8EncryptorBuilder;
import org.bouncycastle.operator.OutputEncryptor;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/**
 * Generates a test certificate authority and certificates that it signs. It writes them as PEM
 * files ({@code ca.crt}, {@code tls.crt}, {@code tls.key}, as in a Kubernetes TLS Secret) and as
 * PKCS12 key and trust stores. The TLS tests use them. The repository contains none of them.
 */
public final class TestCertificates {

    /** A certificate authority that signs server and client certificates. */
    public static final class Authority {

        private final String name;
        private final KeyPair keys;
        private final X509Certificate certificate;

        private Authority(String name, KeyPair keys, X509Certificate certificate) {
            this.name = name;
            this.keys = keys;
            this.certificate = certificate;
        }

        public X509Certificate certificate() {
            return certificate;
        }

        /** Writes the CA certificate as PEM. */
        public Path writeCa(Path file) {
            writePem(file, certificate);
            return file;
        }

        /** Writes the CA certificate as PKCS12 trust store. */
        public Path writeTruststore(Path file, String password) {
            try {
                KeyStore store = KeyStore.getInstance("PKCS12");
                store.load(null, null);
                store.setCertificateEntry(name.toLowerCase(), certificate);
                try (OutputStream out = Files.newOutputStream(file)) {
                    store.store(out, password.toCharArray());
                }
                return file;
            } catch (IOException | GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }

        /** A certificate for a server with the given DNS names and IP addresses (subject alternative names). */
        public Issued server(String commonName, List<String> names, Duration validity) {
            return issue(commonName, names, KeyPurposeId.id_kp_serverAuth, Instant.now().minus(Duration.ofHours(1)),
                    Instant.now().plus(validity));
        }

        /** A certificate for a client (mutual TLS). */
        public Issued client(String commonName, Duration validity) {
            return issue(commonName, List.of(), KeyPurposeId.id_kp_clientAuth, Instant.now().minus(Duration.ofHours(1)),
                    Instant.now().plus(validity));
        }

        /** A certificate whose validity ended in the past. */
        public Issued expiredServer(String commonName, List<String> names) {
            return issue(commonName, names, KeyPurposeId.id_kp_serverAuth, Instant.now().minus(Duration.ofDays(10)),
                    Instant.now().minus(Duration.ofDays(1)));
        }

        private Issued issue(String commonName, List<String> names, KeyPurposeId purpose, Instant from, Instant to) {
            try {
                KeyPair pair = rsa();
                X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(new X500Name("CN=" + name),
                        serial(), Date.from(from), Date.from(to), new X500Name("CN=" + commonName + ",O=OMB Test"),
                        pair.getPublic());
                builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(false));
                builder.addExtension(Extension.keyUsage, true,
                        new KeyUsage(KeyUsage.digitalSignature | KeyUsage.keyEncipherment));
                builder.addExtension(Extension.extendedKeyUsage, false, new ExtendedKeyUsage(purpose));
                if (!names.isEmpty()) {
                    List<GeneralName> alternatives = new ArrayList<>();
                    for (String n : names) {
                        alternatives.add(n.matches("[0-9.]+")
                                ? new GeneralName(GeneralName.iPAddress, n)
                                : new GeneralName(GeneralName.dNSName, n));
                    }
                    builder.addExtension(Extension.subjectAlternativeName, false,
                            new GeneralNames(alternatives.toArray(GeneralName[]::new)));
                }
                X509Certificate cert = new JcaX509CertificateConverter()
                        .getCertificate(builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(keys.getPrivate())));
                return new Issued(pair.getPrivate(), cert, certificate);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** A certificate with its private key, issued by an {@link Authority}. */
    public record Issued(PrivateKey key, X509Certificate certificate, X509Certificate ca) {

        /** Writes {@code tls.crt}, {@code tls.key} and {@code ca.crt} into the directory, like a Kubernetes TLS Secret. */
        public Path writePem(Path directory) {
            try {
                Files.createDirectories(directory);
                TestCertificates.writePem(directory.resolve("tls.crt"), certificate);
                TestCertificates.writePem(directory.resolve("tls.key"), key);
                TestCertificates.writePem(directory.resolve("ca.crt"), ca);
                return directory;
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }

        /** Writes the private key encrypted with the password (PKCS#8, PEM). */
        public Path writeEncryptedKey(Path file, String password) {
            try {
                OutputEncryptor encryptor = new JceOpenSSLPKCS8EncryptorBuilder(JcaPKCS8Generator.AES_256_CBC)
                        .setProvider(new org.bouncycastle.jce.provider.BouncyCastleProvider())
                        .setPassword(password.toCharArray()).build();
                StringWriter text = new StringWriter();
                try (JcaPEMWriter writer = new JcaPEMWriter(text)) {
                    writer.writeObject(new JcaPKCS8Generator(key, encryptor));
                }
                Files.writeString(file, text.toString());
                return file;
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        /** Writes key and certificate chain as PKCS12 key store. */
        public Path writeKeystore(Path file, String password) {
            try {
                KeyStore store = KeyStore.getInstance("PKCS12");
                store.load(null, null);
                store.setKeyEntry("omb", key, password.toCharArray(), new java.security.cert.Certificate[] {certificate, ca});
                try (OutputStream out = Files.newOutputStream(file)) {
                    store.store(out, password.toCharArray());
                }
                return file;
            } catch (IOException | GeneralSecurityException e) {
                throw new IllegalStateException(e);
            }
        }
    }

    private TestCertificates() {
    }

    /** A new certificate authority, valid for the given time. */
    public static Authority authority(String name, Duration validity) {
        try {
            KeyPair pair = rsa();
            X500Name subject = new X500Name("CN=" + name);
            X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(subject, serial(),
                    Date.from(Instant.now().minus(Duration.ofHours(1))), Date.from(Instant.now().plus(validity)), subject,
                    pair.getPublic());
            builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
            builder.addExtension(Extension.keyUsage, true, new KeyUsage(KeyUsage.keyCertSign | KeyUsage.cRLSign));
            X509Certificate cert = new JcaX509CertificateConverter()
                    .getCertificate(builder.build(new JcaContentSignerBuilder("SHA256withRSA").build(pair.getPrivate())));
            return new Authority(name, pair, cert);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Makes the files readable for the non-root users of the broker containers. */
    public static void makeReadable(Path directory) {
        try (var files = Files.walk(directory)) {
            for (Path p : files.toList()) {
                Files.setPosixFilePermissions(p, PosixFilePermissions.fromString(Files.isDirectory(p) ? "rwxr-xr-x" : "rw-r--r--"));
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static KeyPair rsa() throws GeneralSecurityException {
        KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(2048);
        return generator.generateKeyPair();
    }

    private static BigInteger serial() {
        return new BigInteger(64, new SecureRandom());
    }

    private static void writePem(Path file, Object object) {
        try {
            StringWriter text = new StringWriter();
            try (JcaPEMWriter writer = new JcaPEMWriter(text)) {
                writer.writeObject(object instanceof PrivateKey key ? new JcaPKCS8Generator(key, null) : object);
            }
            Files.writeString(file, text.toString());
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
