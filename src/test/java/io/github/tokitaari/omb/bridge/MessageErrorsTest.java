package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.ConnectException;
import java.util.List;

import com.azure.core.amqp.exception.AmqpErrorCondition;
import com.azure.core.amqp.exception.AmqpException;
import com.azure.messaging.servicebus.ServiceBusErrorSource;
import com.azure.messaging.servicebus.ServiceBusException;
import com.ibm.mq.MQException;
import jakarta.jms.JMSException;
import org.apache.camel.NoTypeConversionAvailableException;
import org.apache.camel.RuntimeCamelException;
import org.junit.jupiter.api.Test;

/**
 * The bridge finds errors that the message itself causes, and parks them immediately with no
 * retries. Errors of the surroundings are different. See docs/testing/test-catalog.md (T-102).
 */
class MessageErrorsTest {

    private static final MessageErrors BUILT_IN = MessageErrors.builtIn();

    @Test
    void failuresOfFilterTransformAndFileNameAreMessageErrors() {
        assertThat(BUILT_IN.isMessageError(new MessageErrorException("transform failed", new StringIndexOutOfBoundsException())))
                .isTrue();
        // However deeply wrapped.
        assertThat(BUILT_IN.isMessageError(new RuntimeCamelException(new IllegalStateException(
                new MessageErrorException("bad file name", null))))).isTrue();
    }

    @Test
    void conversionFailuresAreMessageErrors() {
        assertThat(BUILT_IN.isMessageError(new NoTypeConversionAvailableException("x", byte[].class))).isTrue();
        assertThat(BUILT_IN.isMessageError(new java.nio.charset.MalformedInputException(1))).isTrue();
    }

    @Test
    void ibmMqMessageTooLargeIsAMessageErrorButNotAuthorisedIsNot() {
        assertThat(BUILT_IN.isMessageError(jms(new MQException(2, 2030, null)))).as("too big for queue").isTrue();
        assertThat(BUILT_IN.isMessageError(jms(new MQException(2, 2031, null)))).as("too big for qmgr").isTrue();
        // The JMS client often only names the reason in the text.
        assertThat(BUILT_IN.isMessageError(new JMSException(
                "JMSWMQ2007: Failed to send a message to destination 'Q'. ... '2030' ('MQRC_MSG_TOO_BIG_FOR_Q')")))
                .isTrue();
        assertThat(BUILT_IN.isMessageError(jms(new MQException(2, 2035, null)))).as("not authorised").isFalse();
        assertThat(BUILT_IN.isMessageError(jms(new MQException(2, 2009, null)))).as("connection broken").isFalse();
    }

    @Test
    void rabbitMqMessageTooLargeIsAMessageErrorButUnroutableIsNot() {
        assertThat(BUILT_IN.isMessageError(new ReliableRabbitSender.RabbitDeliveryException(
                "publisher confirm failed", new java.io.IOException("channel error; protocol method: #method<channel.close>"
                        + "(reply-code=406, reply-text=PRECONDITION_FAILED - message size 5000 is larger than configured"
                        + " max size 4096, class-id=60, method-id=40)")))).isTrue();
        assertThat(BUILT_IN.isMessageError(new ReliableRabbitSender.RabbitDeliveryException(
                "message was unroutable (exchange '', routing key 'missing')", null))).isFalse();
        assertThat(BUILT_IN.isMessageError(new ReliableRabbitSender.RabbitDeliveryException(
                "no publisher confirm within PT30S", null))).isFalse();
    }

    @Test
    void serviceBusMessageTooLargeIsAMessageErrorButATimeoutIsNot() {
        assertThat(BUILT_IN.isMessageError(new ServiceBusException(new AmqpException(false,
                AmqpErrorCondition.LINK_PAYLOAD_SIZE_EXCEEDED, "too large", null), ServiceBusErrorSource.SEND))).isTrue();
        assertThat(BUILT_IN.isMessageError(new ServiceBusException(new AmqpException(true,
                AmqpErrorCondition.TIMEOUT_ERROR, "timeout", null), ServiceBusErrorSource.SEND))).isFalse();
    }

    @Test
    void outagesAreNotMessageErrors() {
        assertThat(BUILT_IN.isMessageError(new RuntimeCamelException(new ConnectException("Connection refused")))).isFalse();
        assertThat(BUILT_IN.isMessageError(new IllegalStateException("anything else"))).isFalse();
        assertThat(BUILT_IN.isMessageError(null)).isFalse();
    }

    @Test
    void ownErrorClassesCountWithSubclassesAndWrapped() {
        MessageErrors own = MessageErrors.of(List.of("java.lang.IllegalArgumentException"));

        assertThat(own.isMessageError(new RuntimeCamelException(new NumberFormatException("x")))).isTrue();
        assertThat(own.isMessageError(new IllegalStateException("x"))).isFalse();
        // The built-in errors still count.
        assertThat(own.isMessageError(new MessageErrorException("x", null))).isTrue();
    }

    @Test
    void aCauseCycleEnds() {
        Exception a = new IllegalStateException("a");
        Exception b = new IllegalStateException("b", a);
        a.initCause(b);

        assertThat(BUILT_IN.isMessageError(a)).isFalse();
    }

    private static JMSException jms(Exception linked) {
        JMSException e = new JMSException("send failed");
        e.setLinkedException(linked);
        return e;
    }
}
