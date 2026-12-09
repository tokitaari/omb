package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import io.github.tokitaari.omb.config.AfterRead;
import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.EndpointType;
import io.github.tokitaari.omb.config.MessageFormat;
import org.junit.jupiter.api.Test;

/** Unit tests for the failure details of dead letters. See docs/testing/test-catalog.md (T-34). */
class DeadLetterDetailsTest {

    @Test
    void describesEachSourceKind() {
        assertThat(DeadLetterDetails.describe(new EndpointDefinition(EndpointType.IBMMQ, "Q.IN", null, null,
                null, null, null, null, null))).isEqualTo("ibmmq:Q.IN");
        assertThat(DeadLetterDetails.describe(new EndpointDefinition(EndpointType.RABBITMQ, "orders", null, null,
                null, null, null, null, null))).isEqualTo("rabbitmq:orders");
        assertThat(DeadLetterDetails.describe(new EndpointDefinition(EndpointType.SMB, null, null, null,
                null, "nas", "outbox", null, AfterRead.MOVE))).isEqualTo("smb:nas:outbox");
    }

    @Test
    void reasonIsClassAndMessageAndIsCappedAt1000Characters() {
        assertThat(DeadLetterDetails.reason(new IllegalStateException("broken"))).isEqualTo("java.lang.IllegalStateException: broken");
        assertThat(DeadLetterDetails.reason(null)).isEqualTo("unknown");

        String reason = DeadLetterDetails.reason(new IllegalStateException("x".repeat(5000)));
        assertThat(reason).hasSize(1000).endsWith("...");
    }

    @Test
    void ibmMqDeadLettersAreAlwaysWrittenInJmsFormatToKeepTheDetails() {
        EndpointDefinition mqstr = new EndpointDefinition(EndpointType.IBMMQ, "DLQ", null, null,
                MessageFormat.MQSTR, null, null, null, null);
        EndpointDefinition rabbit = new EndpointDefinition(EndpointType.RABBITMQ, "dlq", null, null,
                null, null, null, null, null);

        assertThat(BridgeRoutes.asDeadLetterTarget(mqstr).messageFormat()).isEqualTo(MessageFormat.JMS);
        assertThat(BridgeRoutes.asDeadLetterTarget(mqstr).queue()).isEqualTo("DLQ");
        assertThat(BridgeRoutes.asDeadLetterTarget(rabbit)).isSameAs(rabbit);
    }
}
