package io.github.tokitaari.omb.configstore;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.tokitaari.omb.config.ConfigCodec;
import io.github.tokitaari.omb.config.ConfigFormat;
import io.github.tokitaari.omb.config.OmbProperties;
import org.junit.jupiter.api.Test;

/**
 * Which routes a configuration change touches; all others keep running.
 * See docs/testing/test-catalog.md (T-52).
 */
class RouteChangesTest {

    private static final String BASE = """
            omb:
              smb:
                nas: {host: nas, share: s, username: u, password: "${P}"}
                other: {host: other, share: s, username: u, password: "${P}"}
              routes:
                - id: to-nas
                  source: {type: rabbitmq, queue: a}
                  target: {type: smb, connection: nas, directory: in}
                - id: plain
                  source: {type: rabbitmq, queue: b}
                  target: {type: rabbitmq, queue: c}
            """;

    private static OmbProperties read(String yaml) {
        ConfigCodec.Result result = new ConfigCodec().read(yaml, ConfigFormat.YAML);
        assertThat(result.errors()).isEmpty();
        return result.config();
    }

    @Test
    void identicalConfigurationsHaveNoChanges() {
        assertThat(RouteChanges.between(read(BASE), read(BASE)).isEmpty()).isTrue();
    }

    @Test
    void aChangedSmbConnectionChangesOnlyTheRoutesThatUseIt() {
        RouteChanges changes = RouteChanges.between(read(BASE), read(BASE.replace("host: nas,", "host: nas2,")));
        assertThat(changes.changed()).containsExactly("to-nas");
        assertThat(changes.added()).isEmpty();
        assertThat(changes.removed()).isEmpty();

        // An unused connection does not touch any route.
        assertThat(RouteChanges.between(read(BASE), read(BASE.replace("host: other,", "host: other2,"))).isEmpty())
                .isTrue();
    }

    @Test
    void addedChangedAndRemovedRoutesAreListedSeparately() {
        String after = """
                omb:
                  routes:
                    - id: plain
                      source: {type: rabbitmq, queue: b}
                      target: {type: rabbitmq, queue: d}
                    - id: new
                      source: {type: rabbitmq, queue: e}
                      target: {type: rabbitmq, queue: f}
                """;
        RouteChanges changes = RouteChanges.between(read(BASE), read(after));
        assertThat(changes.describe()).containsExactly("added: new", "changed: plain", "removed: to-nas");
        assertThat(changes.toStop()).containsExactly("plain", "to-nas");
        assertThat(changes.toStart()).containsExactly("new", "plain");
    }

    @Test
    void aChangedRabbitMqOrIbmMqConnectionChangesOnlyTheRoutesThatUseIt() {
        String base = """
                omb:
                  rabbitmq:
                    connections:
                      partner: {host: rmq, username: u, password: "${P}"}
                  ibmmq:
                    connections:
                      central: {queue-manager: QM2, channel: CH, conn-name: "mq2(1414)"}
                  routes:
                    - id: to-partner
                      source: {type: rabbitmq, queue: a}
                      target: {type: rabbitmq, connection: partner, queue: b}
                    - id: from-central
                      source: {type: ibmmq, connection: central, queue: IN}
                      target: {type: rabbitmq, queue: c}
                    - id: default-only
                      source: {type: ibmmq, queue: IN2}
                      target: {type: rabbitmq, queue: d}
                """;
        // See docs/testing/test-catalog.md (T-84).
        assertThat(RouteChanges.between(read(base), read(base.replace("host: rmq,", "host: rmq2,"))).changed())
                .containsExactly("to-partner");
        assertThat(RouteChanges.between(read(base), read(base.replace("QM2", "QM3"))).changed())
                .containsExactly("from-central");
        // Switching an endpoint to another connection changes the route as well.
        assertThat(RouteChanges.between(read(base), read(base.replace("connection: partner, ", ""))).changed())
                .containsExactly("to-partner");
    }
}
