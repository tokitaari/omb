package io.github.tokitaari.omb.bridge;

import javax.sql.DataSource;

import io.github.tokitaari.omb.config.BridgeRouteDefinition;
import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.MessageFormat;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.config.RedeliveryPolicy;
import org.apache.camel.Expression;
import org.apache.camel.LoggingLevel;
import org.apache.camel.component.jms.JmsConstants;
import org.apache.camel.processor.idempotent.jdbc.JdbcMessageIdRepository;
import org.apache.camel.builder.RouteBuilder;
import org.apache.camel.model.ProcessorDefinition;
import org.apache.camel.model.RouteDefinition;
import org.apache.camel.model.errorhandler.DeadLetterChannelDefinition;
import org.apache.camel.model.errorhandler.DefaultErrorHandlerDefinition;

/**
 * Turns each configured {@link BridgeRouteDefinition} into a Camel route:
 * source → filter → transform → target.
 *
 * <p>Delivery is at-least-once: the source message is only acknowledged (RabbitMQ) or committed
 * (IBM MQ, transacted session) after the target accepted it or it was moved to the dead-letter
 * endpoint. Each route uses a single consumer and retries in place, so message order is kept.
 *
 * <p>Duplicates are filtered by source message id, stored in the database once the message is done
 * and before the source is acknowledged. A duplicate can only occur if the process dies after the
 * target accepted the message but before the id was stored.
 */
public class BridgeRoutes extends RouteBuilder {

    private final OmbProperties properties;
    private final ReliableRabbitSender rabbitSender;
    private final DataSource dataSource;

    public BridgeRoutes(OmbProperties properties, ReliableRabbitSender rabbitSender, DataSource dataSource) {
        this.properties = properties;
        this.rabbitSender = rabbitSender;
        this.dataSource = dataSource;
    }

    @Override
    public void configure() {
        for (BridgeRouteDefinition route : properties.routes()) {
            configureRoute(route);
        }
    }

    private void configureRoute(BridgeRouteDefinition route) {
        RouteDefinition definition = from(sourceUri(route.source()))
                .routeId(route.id())
                .errorHandler(errorHandler(route));

        if (route.deadLetter() != null) {
            String deadLetterRoute = "direct:omb-dead-letter-" + route.id();
            // Failures here are not handled, so the source message is not acknowledged.
            ProcessorDefinition<?> deadLetter = from(deadLetterRoute)
                    .routeId(route.id() + "-dead-letter")
                    .errorHandler(noErrorHandler())
                    .log(LoggingLevel.WARN, "Moving message to dead letter after failure: ${exception.message}");
            deliver(deadLetter, route.deadLetter());
        }

        JdbcMessageIdRepository processedIds = new JdbcMessageIdRepository(dataSource, route.id());
        processedIds.setCreateTableIfNotExists(false);
        ProcessorDefinition<?> pipeline = definition
                .idempotentConsumer(sourceMessageId(), processedIds)
                // Store the id only after the message is done, so a crash never marks an undelivered message.
                .eager(false)
                .skipDuplicate(true);
        if (route.filter() != null && !route.filter().isBlank()) {
            pipeline = pipeline.filter().simple(route.filter());
        }
        if (route.transform() != null && !route.transform().isBlank()) {
            pipeline = pipeline.transform().simple(route.transform());
        }
        deliver(pipeline, route.target());
    }

    private DefaultErrorHandlerDefinition errorHandler(BridgeRouteDefinition route) {
        RedeliveryPolicy policy = route.redelivery();
        DefaultErrorHandlerDefinition builder;
        if (route.deadLetter() == null) {
            builder = defaultErrorHandler();
        } else {
            DeadLetterChannelDefinition dlc = deadLetterChannel("direct:omb-dead-letter-" + route.id());
            // Park the message as it arrived, and fail (no acknowledge) if parking itself fails.
            dlc.setDeadLetterHandleNewException("false");
            dlc.useOriginalMessage();
            builder = dlc;
        }
        builder
                .maximumRedeliveries(policy.maxRedeliveries())
                .redeliveryDelay(policy.initialDelay().toMillis())
                .useExponentialBackOff()
                .backOffMultiplier(2)
                .maximumRedeliveryDelay(policy.maxDelay().toMillis())
                .retryAttemptedLogLevel(LoggingLevel.WARN)
                .logExhausted(true);
        return builder;
    }

    private void deliver(ProcessorDefinition<?> pipeline, EndpointDefinition target) {
        switch (target.type()) {
            case IBMMQ -> {
                if (target.messageFormat() == MessageFormat.MQSTR) {
                    // targetClient=1 (MQ) omits the RFH2 header; a text message is written as MQSTR.
                    pipeline.setHeader(JmsConstants.JMS_DESTINATION_NAME,
                                    constant("queue:///" + target.queue() + "?targetClient=1"))
                            .to("ibmmq:queue:" + target.queue() + "?jmsMessageType=Text");
                } else {
                    pipeline.to("ibmmq:queue:" + target.queue());
                }
            }
            case RABBITMQ -> pipeline.process(exchange ->
                    rabbitSender.send(exchange, target.exchange(), target.publishRoutingKey()));
        }
    }

    /**
     * The id the source system gave the message; messages without one get a unique key and are
     * therefore never treated as duplicates.
     */
    private static Expression sourceMessageId() {
        return new org.apache.camel.support.ExpressionAdapter() {
            @Override
            public Object evaluate(org.apache.camel.Exchange exchange) {
                String id = exchange.getMessage().getHeader("JMSMessageID", String.class);
                if (id == null) {
                    id = exchange.getMessage().getHeader("CamelSpringRabbitmqMessageId", String.class);
                }
                return id != null ? id : "no-id:" + exchange.getExchangeId();
            }
        };
    }

    static String sourceUri(EndpointDefinition source) {
        return switch (source.type()) {
            // Transacted session (see IbmMqConfiguration) with a single consumer keeps order.
            case IBMMQ -> "ibmmq:queue:" + source.queue()
                    + "?concurrentConsumers=1&maxConcurrentConsumers=1";
            // Auto acknowledge after successful processing; prefetch 1 and one consumer keep order.
            // Unhandled failures are requeued rather than dropped.
            case RABBITMQ -> "spring-rabbitmq:default?queues=" + source.queue()
                    + "&autoDeclare=false&concurrentConsumers=1&prefetchCount=1"
                    + "&acknowledgeMode=AUTO&rejectAndDontRequeue=false";
        };
    }
}
