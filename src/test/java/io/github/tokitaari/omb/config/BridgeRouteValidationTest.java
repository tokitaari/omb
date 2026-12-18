package io.github.tokitaari.omb.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Route definitions must be rejected at startup when they are incomplete, so that a misconfigured
 * bridge never starts and silently drops messages. See docs/testing/test-catalog.md (T-05).
 */
class BridgeRouteValidationTest {

    private static final EndpointDefinition MQ = endpoint(EndpointType.IBMMQ, "DEV.QUEUE.1", null, null);
    private static final EndpointDefinition RABBIT = new EndpointDefinition(
            EndpointType.RABBITMQ, null, "", "omb.in", null, null, null, null, null);

    private static final SmbConnection NAS = new SmbConnection("nas.example", null, "Shared", "omb", "secret", null);

    private static EndpointDefinition endpoint(EndpointType type, String queue, String connection, String directory) {
        return new EndpointDefinition(type, queue, null, null, null, connection, directory, null, null);
    }

    @Test
    void completeRouteIsAcceptedWithDefaults() {
        BridgeRouteDefinition route = new BridgeRouteDefinition("r1", MQ, RABBIT, null, null, null, null);

        assertThat(route.redelivery().maxRedeliveries()).isEqualTo(-1);
        assertThat(route.redelivery().initialDelay()).isEqualTo(Duration.ofSeconds(1));
        assertThat(route.redelivery().maxDelay()).isEqualTo(Duration.ofMinutes(1));
        assertThat(route.deadLetter()).isNull();
    }

    @Test
    void routeWithoutIdIsRejected() {
        assertThatThrownBy(() -> new BridgeRouteDefinition(" ", MQ, RABBIT, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("id");
    }

    @Test
    void routeWithoutSourceOrTargetIsRejected() {
        assertThatThrownBy(() -> new BridgeRouteDefinition("r1", null, RABBIT, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("r1").hasMessageContaining("source");
        assertThatThrownBy(() -> new BridgeRouteDefinition("r1", MQ, null, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("r1").hasMessageContaining("target");
    }

    @Test
    void ibmMqEndpointNeedsQueue() {
        assertThatThrownBy(() -> endpoint(EndpointType.IBMMQ, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("queue");
    }

    @Test
    void rabbitMqEndpointNeedsQueueOrRoutingKey() {
        assertThatThrownBy(() -> endpoint(EndpointType.RABBITMQ, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("queue or routing-key");
    }

    @Test
    void ibmMqEndpointWritesPlainMqstrByDefault() {
        assertThat(MQ.messageFormat()).isEqualTo(MessageFormat.MQSTR);
        assertThat(new EndpointDefinition(EndpointType.IBMMQ, "Q", null, null, MessageFormat.JMS, null, null, null, null).messageFormat())
                .isEqualTo(MessageFormat.JMS);
    }

    @Test
    void messageFormatOnRabbitMqEndpointIsRejected() {
        assertThatThrownBy(() -> new EndpointDefinition(EndpointType.RABBITMQ, "q", null, null, MessageFormat.JMS, null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("message-format");
    }

    @Test
    void smbEndpointNeedsConnectionAndDirectory() {
        assertThatThrownBy(() -> endpoint(EndpointType.SMB, null, null, "in"))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("connection");
        assertThatThrownBy(() -> endpoint(EndpointType.SMB, null, "nas", null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("directory");
    }

    @Test
    void smbSourceMovesProcessedFilesToDoneByDefault() {
        assertThat(endpoint(EndpointType.SMB, null, "nas", "in").afterRead()).isEqualTo(AfterRead.MOVE);
    }

    @Test
    void routeReferencingUnknownSmbConnectionIsRejected() {
        BridgeRouteDefinition route = new BridgeRouteDefinition("files", endpoint(EndpointType.SMB, null, "nas", "in"),
                RABBIT, null, null, null, null);
        assertThatThrownBy(() -> new OmbProperties(List.of(route), Map.of()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("files").hasMessageContaining("nas");
        assertThat(new OmbProperties(List.of(route), Map.of("nas", NAS)).routes()).hasSize(1);
    }

    @Test
    void smbConnectionNeedsHostShareAndUser() {
        assertThatThrownBy(() -> new SmbConnection(null, null, "Shared", "omb", "x", null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("host");
        assertThatThrownBy(() -> new SmbConnection("h", null, null, "omb", "x", null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("share");
        assertThatThrownBy(() -> new SmbConnection("h", null, "Shared", null, "x", null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("username");
        assertThat(NAS.port()).isEqualTo(445);
    }

    @Test
    void finiteRedeliveryWithoutDeadLetterIsRejected() {
        // Otherwise messages would be dropped after the last attempt.
        RedeliveryPolicy finite = new RedeliveryPolicy(3, null, null);
        assertThatThrownBy(() -> new BridgeRouteDefinition("r1", MQ, RABBIT, null, null, finite, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("dead-letter");
    }

    @Test
    void duplicateRouteIdsAreRejected() {
        BridgeRouteDefinition route = new BridgeRouteDefinition("r1", MQ, RABBIT, null, null, null, null);
        assertThatThrownBy(() -> new OmbProperties(List.of(route, route), null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("r1");
    }

    @Test
    void routeIdsAreLimitedToSafeCharacters() {
        // Ids appear in URLs, metric labels and Camel endpoint names.
        new BridgeRouteDefinition("orders-to-mq_2.v1", MQ, RABBIT, null, null, null, null);
        for (String id : new String[] {"a b", "x/y", "<script>", "a".repeat(101)}) {
            assertThatThrownBy(() -> new BridgeRouteDefinition(id, MQ, RABBIT, null, null, null, null))
                    .as(id).isInstanceOf(IllegalArgumentException.class).hasMessageContaining("route id");
        }
    }

    private static EndpointDefinition smbSource(Duration stableFor) {
        return new EndpointDefinition(EndpointType.SMB, null, null, null, null, "nas", "in", null, null, stableFor, null);
    }

    @Test
    void stableForAppliesOnlyToSmbSources() {
        BridgeRouteDefinition route = new BridgeRouteDefinition("r1", smbSource(Duration.ofSeconds(30)), RABBIT,
                null, null, null, null);
        assertThat(route.source().stableFor()).isEqualTo(Duration.ofSeconds(30));
        assertThat(smbSource(null).stableFor()).isNull();

        assertThatThrownBy(() -> new BridgeRouteDefinition("r1", MQ, smbSource(Duration.ofSeconds(5)),
                null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("stable-for")
                .hasMessageContaining("source");
        assertThatThrownBy(() -> new EndpointDefinition(EndpointType.RABBITMQ, "q", null, null, null, null, null,
                null, null, Duration.ofSeconds(5), null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("stable-for applies only to smb");
        assertThatThrownBy(() -> smbSource(Duration.ofSeconds(-1)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("stable-for");
    }

    private static EndpointDefinition smbSourceWithDoneRetention(AfterRead afterRead, Duration doneRetention) {
        return new EndpointDefinition(EndpointType.SMB, null, null, null, null, "nas", "in", null, afterRead, null,
                null, null, null, null, doneRetention);
    }

    /** T-220 */
    @Test
    void doneRetentionAppliesOnlyToSmbSourcesThatMoveFiles() {
        BridgeRouteDefinition route = new BridgeRouteDefinition("r1", smbSourceWithDoneRetention(null,
                Duration.ofDays(30)), RABBIT, null, null, null, null);
        assertThat(route.source().doneRetention()).isEqualTo(Duration.ofDays(30));
        assertThat(smbSource(null).doneRetention()).isNull();

        assertThatThrownBy(() -> smbSourceWithDoneRetention(AfterRead.DELETE, Duration.ofDays(30)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("done-retention")
                .hasMessageContaining("after-read: move");
        assertThatThrownBy(() -> new EndpointDefinition(EndpointType.RABBITMQ, "q", null, null, null, null, null,
                null, null, null, null, null, null, null, Duration.ofDays(1)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("done-retention applies only to smb");
        assertThatThrownBy(() -> new BridgeRouteDefinition("r1", MQ, smbSourceWithDoneRetention(null,
                Duration.ofDays(1)), null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("done-retention")
                .hasMessageContaining("source");
        assertThatThrownBy(() -> smbSourceWithDoneRetention(null, Duration.ofHours(23)))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("done-retention")
                .hasMessageContaining("at least 1d");
    }

    private static EndpointDefinition rabbitWithRetention(Duration retention) {
        return new EndpointDefinition(EndpointType.RABBITMQ, "dlq", null, null, null, null, null, null, null, null,
                retention);
    }

    @Test
    void retentionAppliesOnlyToDeadLetterEndpoints() {
        BridgeRouteDefinition route = new BridgeRouteDefinition("r1", MQ, RABBIT, null, null,
                new RedeliveryPolicy(1, null, null), rabbitWithRetention(Duration.ofDays(30)));
        assertThat(route.deadLetter().retention()).isEqualTo(Duration.ofDays(30));

        assertThatThrownBy(() -> new BridgeRouteDefinition("r1", MQ, rabbitWithRetention(Duration.ofDays(1)),
                null, null, null, null))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("retention")
                .hasMessageContaining("dead-letter");
        assertThatThrownBy(() -> rabbitWithRetention(Duration.ZERO))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("retention must be positive");
    }
}
