package io.github.tokitaari.omb.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

/**
 * Routes can name the same dead-letter queue. The bridge must know which routes share one, so that
 * each route sees only its own dead letters. SMB files have no route, so the bridge refuses a shared
 * SMB directory. See docs/testing/test-catalog.md (T-97).
 */
class DeadLetterSharingTest {

    private static final EndpointDefinition SOURCE = queue(EndpointType.IBMMQ, "IN", null);
    private static final EndpointDefinition TARGET = queue(EndpointType.IBMMQ, "OUT", null);
    private static final SmbConnection NAS = new SmbConnection("nas.example", null, "Shared", "omb", "secret", null);

    private static EndpointDefinition queue(EndpointType type, String queue, String connection) {
        return new EndpointDefinition(type, queue, null, null, null, connection, null, null, null);
    }

    private static EndpointDefinition smb(String directory) {
        return new EndpointDefinition(EndpointType.SMB, null, null, null, null, "nas", directory, null, null);
    }

    private static BridgeRouteDefinition route(String id, EndpointDefinition deadLetter) {
        return new BridgeRouteDefinition(id, SOURCE, TARGET, null, null,
                deadLetter == null ? null : new RedeliveryPolicy(1, null, null), deadLetter);
    }

    @Test
    void routesNamingTheSameQueueOnTheSameConnectionShareIt() {
        DeadLetterSharing sharing = DeadLetterSharing.of(List.of(
                route("a", queue(EndpointType.RABBITMQ, "dlq", null)),
                // The default connection, written out, is the same connection.
                route("b", queue(EndpointType.RABBITMQ, "dlq", "default")),
                route("c", queue(EndpointType.RABBITMQ, "dlq-c", null)),
                route("d", queue(EndpointType.IBMMQ, "DLQ", null)),
                route("e", queue(EndpointType.IBMMQ, "DLQ", null)),
                route("f", queue(EndpointType.IBMMQ, "DLQ", null))));

        assertThat(sharing.isShared("a")).isTrue();
        assertThat(sharing.sharedWith("a")).containsExactly("b");
        assertThat(sharing.sharedWith("b")).containsExactly("a");
        assertThat(sharing.group("a")).containsExactlyInAnyOrder("a", "b");
        assertThat(sharing.isShared("c")).isFalse();
        assertThat(sharing.sharedWith("c")).isEmpty();
        assertThat(sharing.group("c")).containsExactly("c");
        assertThat(sharing.sharedWith("e")).containsExactly("d", "f");
    }

    @Test
    void sameQueueNameOnAnotherConnectionOrSystemIsNotShared() {
        DeadLetterSharing sharing = DeadLetterSharing.of(List.of(
                route("a", queue(EndpointType.RABBITMQ, "dlq", null)),
                route("b", queue(EndpointType.RABBITMQ, "dlq", "second")),
                route("c", queue(EndpointType.IBMMQ, "dlq", null)),
                route("d", null)));

        assertThat(List.of("a", "b", "c", "d")).allSatisfy(id -> assertThat(sharing.isShared(id)).isFalse());
        assertThat(sharing.isShared("unknown")).isFalse();
    }

    @Test
    void queueNamesAreCaseSensitive() {
        DeadLetterSharing sharing = DeadLetterSharing.of(List.of(
                route("a", queue(EndpointType.RABBITMQ, "dlq", null)),
                route("b", queue(EndpointType.RABBITMQ, "DLQ", null))));

        assertThat(sharing.isShared("a")).isFalse();
    }

    @Test
    void sharedSmbDeadLetterDirectoryIsRefused() {
        // SMB ignores case and surrounding slashes, so these are the same directory.
        List<BridgeRouteDefinition> routes = List.of(route("a", smb("errors")), route("b", smb("/Errors/")));

        assertThatThrownBy(() -> new OmbProperties(routes, Map.of("nas", NAS), Map.of()))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("'a'").hasMessageContaining("'b'")
                .hasMessageContaining("own dead-letter directory");
    }

    @Test
    void separateSmbDeadLetterDirectoriesAndSharedQueuesAreAccepted() {
        List<BridgeRouteDefinition> routes = List.of(route("a", smb("errors/a")), route("b", smb("errors/b")),
                route("c", queue(EndpointType.IBMMQ, "DLQ", null)), route("d", queue(EndpointType.IBMMQ, "DLQ", null)));

        assertThat(new OmbProperties(routes, Map.of("nas", NAS), Map.of()).routes()).hasSize(4);
    }
}
