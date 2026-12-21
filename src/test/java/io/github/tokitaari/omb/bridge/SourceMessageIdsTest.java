package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import org.apache.camel.Exchange;
import org.apache.camel.impl.DefaultCamelContext;
import org.apache.camel.support.DefaultExchange;
import org.junit.jupiter.api.Test;

/**
 * The key of a message for duplicate detection. A RabbitMQ message without a message id uses the
 * source message id header of an earlier bridge. See docs/testing/test-catalog.md (T-254).
 */
class SourceMessageIdsTest {

    private static Exchange exchange() {
        return new DefaultExchange(new DefaultCamelContext());
    }

    @Test
    void theIdOfTheBrokerComesFirst() {
        Exchange exchange = exchange();
        exchange.getMessage().setHeader("JMSMessageID", "ID:414d51");
        exchange.getMessage().setHeader(ReliableRabbitSender.SOURCE_MESSAGE_ID, "other");

        assertThat(SourceMessageIds.key(exchange)).isEqualTo("ID:414d51");
    }

    @Test
    void aRabbitMessageIdComesBeforeTheHeader() {
        Exchange exchange = exchange();
        exchange.getMessage().setHeader("CamelSpringRabbitmqMessageId", "rabbit-1");
        exchange.getMessage().setHeader(ReliableRabbitSender.SOURCE_MESSAGE_ID, "other");

        assertThat(SourceMessageIds.key(exchange)).isEqualTo("rabbit-1");
    }

    @Test
    void aMessageWithoutMessageIdUsesTheSourceMessageIdHeader() {
        Exchange exchange = exchange();
        exchange.getMessage().setHeader(ReliableRabbitSender.SOURCE_MESSAGE_ID, "file:a.txt:1:2");

        assertThat(SourceMessageIds.key(exchange)).isEqualTo("file:a.txt:1:2");
    }

    @Test
    void anEmptyHeaderIsIgnored() {
        Exchange exchange = exchange();
        exchange.getMessage().setHeader(ReliableRabbitSender.SOURCE_MESSAGE_ID, " ");

        assertThat(SourceMessageIds.key(exchange)).isEqualTo("no-id:" + exchange.getExchangeId());
    }

    @Test
    void aFileIsIdentifiedByNameTimeAndSize() {
        Exchange exchange = exchange();
        exchange.getMessage().setHeader(Exchange.FILE_NAME_CONSUMED, "a.txt");
        exchange.getMessage().setHeader(Exchange.FILE_LAST_MODIFIED, 1000L);
        exchange.getMessage().setHeader(Exchange.FILE_LENGTH, 5L);

        assertThat(SourceMessageIds.key(exchange)).isEqualTo("file:a.txt:1000:5");
    }

    @Test
    void aMessageWithoutIdGetsTheIdOfItsExchange() {
        Exchange exchange = exchange();

        assertThat(SourceMessageIds.key(exchange)).isEqualTo("no-id:" + exchange.getExchangeId())
                .isEqualTo(SourceMessageIds.key(exchange));
        assertThat(SourceMessageIds.key(exchange())).isNotEqualTo(SourceMessageIds.key(exchange));
    }

    @Test
    void aLongIdIsStoredAsAHash() {
        Exchange exchange = exchange();
        exchange.getMessage().setHeader(ReliableRabbitSender.SOURCE_MESSAGE_ID, "x".repeat(101));

        assertThat(SourceMessageIds.key(exchange)).startsWith("sha256:").hasSizeLessThanOrEqualTo(100);
    }
}
