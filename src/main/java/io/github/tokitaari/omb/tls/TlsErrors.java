package io.github.tokitaari.omb.tls;

import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Turns the exceptions of failed TLS connections into sentences an operator can act on: which side
 * is wrong and which setting to look at. The connection test shows these instead of the raw JSSE
 * or IBM MQ messages.
 */
public final class TlsErrors {

    private static final Pattern HOST_NAME = Pattern.compile("(?:No subject alternative DNS name matching|No name matching)"
            + " (\\S+) found");
    private static final Pattern IP_ADDRESS = Pattern.compile("No subject alternative names matching IP address (\\S+) found");
    private static final Pattern MQ_REASON = Pattern.compile("reason '?(\\d{4})'?");

    private TlsErrors() {
    }

    /** The explanation of a TLS failure, or {@code null} if the exception is not about TLS. */
    public static String explain(Throwable error) {
        return explain(error, false);
    }

    /**
     * The explanation of a TLS failure, or {@code null} if the exception is not about TLS. With
     * {@code ibmMq}, IBM MQ reason codes about TLS are explained too, when the cause is not known
     * more precisely.
     */
    public static String explain(Throwable error, boolean ibmMq) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof TlsException) {
                return t.getMessage();
            }
        }
        String jsse = jsse(error);
        if (jsse != null) {
            return jsse;
        }
        return ibmMq ? ibmMq(error) : null;
    }

    private static String jsse(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof CertificateExpiredException) {
                return "TLS: the server certificate has expired. Renew it on the server, or check the clock of this host.";
            }
            if (t instanceof CertificateNotYetValidException) {
                return "TLS: the server certificate is not valid yet. Check the clock of this host and of the server.";
            }
        }
        for (Throwable t = error; t != null; t = t.getCause()) {
            String message = t.getMessage() == null ? "" : t.getMessage();
            Matcher host = HOST_NAME.matcher(message);
            if (host.find()) {
                return hostName(host.group(1));
            }
            Matcher ip = IP_ADDRESS.matcher(message);
            if (ip.find()) {
                return hostName(ip.group(1));
            }
            if (message.contains("No subject alternative names present")) {
                return "TLS: the server certificate names no host. Connect with a certificate that lists the host name,"
                        + " or set verify-hostname: false.";
            }
            String lower = message.toLowerCase(Locale.ROOT);
            if (lower.contains("unable to find valid certification path") || lower.contains("pkix path building failed")
                    || lower.contains("pkix path validation failed")) {
                return "TLS: the server certificate is not trusted. It is not signed by the certificate authority in ca"
                        + " or truststore.";
            }
            if (lower.contains("certificate_required") || lower.contains("bad_certificate")
                    || lower.contains("unknown_ca") || lower.contains("handshake_failure") && lower.contains("certificate")) {
                return "TLS: the server requires a client certificate it trusts. Set certificate and private-key, or"
                        + " keystore, with a certificate its certificate authority signed.";
            }
            if (lower.contains("unsupported or unrecognized ssl message") || lower.contains("plaintext connection")) {
                return "TLS: the server does not answer with TLS on this port. Check the port (RabbitMQ uses 5671 for"
                        + " TLS) or switch tls off.";
            }
            if (lower.contains("no appropriate protocol") || lower.contains("no negotiable cipher suite")
                    || lower.contains("protocol_version")) {
                return "TLS: client and server have no TLS version or cipher suite in common.";
            }
        }
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof javax.net.ssl.SSLHandshakeException && t.getMessage() != null
                    && t.getMessage().contains("terminated the handshake")) {
                return "TLS: the server closed the connection during the TLS handshake. Possibly it does not use TLS on"
                        + " this port, or it refused the client certificate.";
            }
        }
        return null;
    }

    private static String hostName(String host) {
        return "TLS: the host name " + host + " is not named in the server certificate. Connect with a name the"
                + " certificate lists, or set verify-hostname: false.";
    }

    private static String ibmMq(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t.getMessage() != null && t.getMessage().contains("AMQ9503")) {
                return "IBM MQ (AMQ9503): the queue manager ended the channel negotiation. A TLS channel that requires"
                        + " a client certificate (SSLCAUTH(REQUIRED)) refuses connections without a trusted one. The"
                        + " queue manager's error log names the cause.";
            }
        }
        for (Throwable t = error; t != null; t = t.getCause()) {
            Matcher reason = MQ_REASON.matcher(t.getMessage() == null ? "" : t.getMessage());
            while (reason.find()) {
                String text = switch (reason.group(1)) {
                    case "2393" -> "TLS did not start. Check the cipher-suite (its Java name, for example"
                            + " TLS_AES_256_GCM_SHA384) and the certificate files.";
                    case "2397" -> "the TLS handshake failed. Possible causes: the channel needs TLS and the connection has none."
                            + " Or the cipher-suite does not match the channel's CipherSpec. Or the queue manager does not"
                            + " trust the client certificate. The queue manager's error log names the cause.";
                    case "2398" -> "the queue manager's certificate does not match peer-name.";
                    case "2399" -> "peer-name is not a valid distinguished name.";
                    default -> null;
                };
                if (text != null) {
                    return "IBM MQ (reason " + reason.group(1) + "): " + text;
                }
            }
        }
        return null;
    }
}
