package io.github.tokitaari.omb.tls;

import java.security.cert.X509Certificate;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.github.tokitaari.omb.config.TlsSettings;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The gauge {@value #NAME} (Prometheus: {@code omb_tls_certificate_expiry_seconds}). It shows the
 * seconds until the first certificate that a connection loaded expires. The labels are
 * {@code system} ({@code rabbitmq}, {@code ibmmq}), {@code connection} and {@code certificate}
 * ({@code ca} or {@code client}). The certificate of the web UI has the labels {@code web},
 * {@code default} and {@code server}. After the expiry, the value is negative. Renewed files apply when
 * the connection opens again (after a restart or a changed configuration). Thus the gauge shows
 * what is in use.
 */
public class TlsCertificateMetrics {

    public static final String NAME = "omb.tls.certificate.expiry";

    private static final Logger LOG = LoggerFactory.getLogger(TlsCertificateMetrics.class);

    private final MeterRegistry registry;
    private final Map<String, List<Meter.Id>> meters = new ConcurrentHashMap<>();

    public TlsCertificateMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /** Shows the certificates of the connection; replaces earlier values of the same connection. */
    public synchronized void register(String system, String connection, TlsSettings tls) {
        remove(system, connection);
        if (!TlsSettings.on(tls)) {
            return;
        }
        TlsContexts.Certificates certificates;
        try {
            certificates = TlsContexts.certificates(tls);
        } catch (TlsException e) {
            LOG.warn("No TLS expiry metric for {} connection '{}': {}", system, connection, e.getMessage());
            return;
        }
        List<Meter.Id> ids = new java.util.ArrayList<>();
        gauge(system, connection, "ca", certificates.trusted(), ids);
        gauge(system, connection, "client", certificates.client(), ids);
        meters.put(key(system, connection), ids);
    }

    /** Shows the certificate of the web UI and the API. */
    public synchronized void registerWeb(X509Certificate certificate) {
        remove("web", "default");
        List<Meter.Id> ids = new java.util.ArrayList<>();
        gauge("web", "default", "server", List.of(certificate), ids);
        meters.put(key("web", "default"), ids);
    }

    /** Removes the values of a closed connection. */
    public synchronized void remove(String system, String connection) {
        List<Meter.Id> ids = meters.remove(key(system, connection));
        if (ids != null) {
            ids.forEach(registry::remove);
        }
    }

    private void gauge(String system, String connection, String kind, List<X509Certificate> certificates,
            List<Meter.Id> ids) {
        Instant earliest = certificates.stream().map(c -> c.getNotAfter().toInstant()).min(Instant::compareTo).orElse(null);
        if (earliest == null) {
            return;
        }
        Gauge gauge = Gauge.builder(NAME, () -> earliest.getEpochSecond() - Instant.now().getEpochSecond())
                .description("Seconds until the earliest TLS certificate of the connection expires; negative after it expired")
                .baseUnit("seconds")
                .tags("system", system, "connection", connection, "certificate", kind)
                .register(registry);
        ids.add(gauge.getId());
    }

    private static String key(String system, String connection) {
        return system + ":" + connection;
    }
}
