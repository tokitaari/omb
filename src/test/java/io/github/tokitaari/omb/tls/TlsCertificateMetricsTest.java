package io.github.tokitaari.omb.tls;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;

import io.github.tokitaari.omb.config.TlsSettings;
import io.github.tokitaari.omb.support.TestCertificates;
import io.github.tokitaari.omb.support.TestCertificates.Authority;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The gauge {@code omb_tls_certificate_expiry_seconds}: seconds until the earliest loaded CA or
 * client certificate of a connection expires. See docs/testing/test-catalog.md (T-89).
 */
class TlsCertificateMetricsTest {

    @TempDir
    Path dir;

    private final SimpleMeterRegistry registry = new SimpleMeterRegistry();
    private final TlsCertificateMetrics metrics = new TlsCertificateMetrics(registry);

    private Gauge gauge(String system, String connection, String certificate) {
        return registry.find(TlsCertificateMetrics.NAME).tags("system", system, "connection", connection,
                "certificate", certificate).gauge();
    }

    @Test
    void reportsSecondsUntilTheCaAndClientCertificatesExpire() {
        Authority ca = TestCertificates.authority("CA", Duration.ofDays(365));
        Path client = ca.client("omb", Duration.ofDays(10)).writePem(dir.resolve("client"));
        TlsSettings tls = new TlsSettings(null, client.resolve("ca.crt").toString(), null, null,
                client.resolve("tls.crt").toString(), client.resolve("tls.key").toString(), null, null, null, null, null, null);

        metrics.register("rabbitmq", "partner", tls);

        assertThat(gauge("rabbitmq", "partner", "ca").value())
                .isCloseTo(Duration.ofDays(365).toSeconds(), within(2.0 * 3600));
        assertThat(gauge("rabbitmq", "partner", "client").value())
                .isCloseTo(Duration.ofDays(10).toSeconds(), within(2.0 * 3600));
    }

    @Test
    void anExpiredCertificateIsNegativeAndAConnectionWithoutClientCertificateHasNoClientRow() {
        Authority ca = TestCertificates.authority("CA", Duration.ofDays(365));
        Path server = ca.expiredServer("x", List.of("x")).writePem(dir.resolve("expired"));
        TlsSettings trustExpired = new TlsSettings(null, server.resolve("tls.crt").toString(), null, null, null, null,
                null, null, null, null, null, null);

        metrics.register("ibmmq", "default", trustExpired);

        assertThat(gauge("ibmmq", "default", "ca").value()).isNegative();
        assertThat(gauge("ibmmq", "default", "client")).isNull();
    }

    @Test
    void removedConnectionsDisappearAndReRegisteringReplacesTheValue() {
        Authority shortCa = TestCertificates.authority("short", Duration.ofDays(5));
        Authority longCa = TestCertificates.authority("long", Duration.ofDays(500));
        TlsSettings first = new TlsSettings(null, shortCa.writeCa(dir.resolve("short.crt")).toString(), null, null,
                null, null, null, null, null, null, null, null);
        TlsSettings second = new TlsSettings(null, longCa.writeCa(dir.resolve("long.crt")).toString(), null, null,
                null, null, null, null, null, null, null, null);

        metrics.register("rabbitmq", "partner", first);
        metrics.register("rabbitmq", "partner", second);
        assertThat(registry.find(TlsCertificateMetrics.NAME).gauges()).hasSize(1);
        assertThat(gauge("rabbitmq", "partner", "ca").value()).isGreaterThan(Duration.ofDays(400).toSeconds());

        metrics.remove("rabbitmq", "partner");
        assertThat(registry.find(TlsCertificateMetrics.NAME).gauges()).isEmpty();
    }

    @Test
    void connectionsWithoutTlsAreNotListed() {
        metrics.register("rabbitmq", "plain", null);
        metrics.register("rabbitmq", "off", new TlsSettings(false, null, null, null, null, null, null, null, null,
                null, null, null));
        assertThat(registry.find(TlsCertificateMetrics.NAME).gauges()).isEmpty();
    }
}
