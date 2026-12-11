package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;

import io.github.tokitaari.omb.config.IbmMqConnection;
import io.github.tokitaari.omb.config.IbmMqConnections;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.config.RabbitMqConnection;
import io.github.tokitaari.omb.config.RabbitMqConnections;
import io.github.tokitaari.omb.config.TlsSettings;
import org.junit.jupiter.api.Test;

/**
 * The overview names every connection that uses TLS without host name verification.
 * See docs/testing/test-catalog.md (T-160).
 */
class WeakTlsOverviewTest {

    private static TlsSettings tls(boolean verifyHostname) {
        return new TlsSettings(null, "/etc/omb/ca.crt", null, null, null, null, null, null, null, verifyHostname,
                null, null);
    }

    private static TlsSettings mqTls(boolean verifyHostname) {
        return new TlsSettings(null, "/etc/omb/ca.crt", null, null, null, null, null, null, null, verifyHostname,
                "ECDHE_RSA_AES_256_GCM_SHA384", null);
    }

    @Test
    void listsConnectionsWithoutHostNameCheck() {
        OmbProperties config = new OmbProperties(List.of(), Map.of(), Map.of(),
                new RabbitMqConnections(Map.of("partner", new RabbitMqConnection("p", 5671, null, "u", null, tls(false)),
                        "safe", new RabbitMqConnection("s", 5671, null, "u", null, tls(true)),
                        "plain", new RabbitMqConnection("x", 5672, null, "u", null, null))),
                new IbmMqConnections(Map.of("central", new IbmMqConnection("QM2", "C", "h(1414)", "u", null, mqTls(false)))));
        RouteOverview overview = new RouteOverview(() -> config, null, null, null,
                Map.of("rabbitmq:default", tls(false), "ibmmq:default", mqTls(true)));

        assertThat(overview.withoutHostnameCheck())
                .containsExactly("ibmmq:central", "rabbitmq:default", "rabbitmq:partner");
    }

    @Test
    void emptyWhenAllConnectionsCheckTheHostName() {
        RouteOverview overview = new RouteOverview(() -> new OmbProperties(List.of(), Map.of()), null, null, null,
                Map.of());
        assertThat(overview.withoutHostnameCheck()).isEmpty();
    }
}
