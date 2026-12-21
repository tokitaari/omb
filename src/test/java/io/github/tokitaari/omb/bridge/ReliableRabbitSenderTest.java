package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.camel.Exchange;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.support.DefaultExchange;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.core.MessageDeliveryMode;

/**
 * Each message to RabbitMQ carries a fixed message id. A copy after a broken link has the same id,
 * so the duplicate check of the next route drops it. See docs/testing/test-catalog.md (T-255).
 */
class ReliableRabbitSenderTest {

    private static Exchange exchange() {
        Exchange exchange = new DefaultExchange(new DefaultCamelContext());
        exchange.getMessage().setBody("hello");
        return exchange;
    }

    @Test
    void theMessageIdIsTheIdOfTheSourceMessage() {
        Exchange exchange = exchange();
        exchange.getMessage().setHeader("JMSMessageID", "ID:414d51");

        Message message = ReliableRabbitSender.toAmqpMessage(exchange);

        assertThat(message.getMessageProperties().getMessageId()).isEqualTo("ID:414d51");
        assertThat(message.getMessageProperties().<String>getHeader(ReliableRabbitSender.SOURCE_MESSAGE_ID))
                .isEqualTo("ID:414d51");
        assertThat(message.getMessageProperties().getDeliveryMode()).isEqualTo(MessageDeliveryMode.PERSISTENT);
    }

    @Test
    void aFileGetsItsFileKeyAsMessageId() {
        Exchange exchange = exchange();
        exchange.getMessage().setHeader(Exchange.FILE_NAME_CONSUMED, "lt-1.txt");
        exchange.getMessage().setHeader(Exchange.FILE_LAST_MODIFIED, 1000L);
        exchange.getMessage().setHeader(Exchange.FILE_LENGTH, 5L);

        assertThat(ReliableRabbitSender.toAmqpMessage(exchange).getMessageProperties().getMessageId())
                .isEqualTo("file:lt-1.txt:1000:5");
    }

    @Test
    void aRetryOfTheSameMessageSendsTheSameId() {
        Exchange exchange = exchange();

        String first = ReliableRabbitSender.toAmqpMessage(exchange).getMessageProperties().getMessageId();
        String retry = ReliableRabbitSender.toAmqpMessage(exchange).getMessageProperties().getMessageId();

        assertThat(first).isEqualTo("no-id:" + exchange.getExchangeId()).isEqualTo(retry);
    }
}
