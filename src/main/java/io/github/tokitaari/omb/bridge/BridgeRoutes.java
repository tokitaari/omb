package io.github.tokitaari.omb.bridge;

import java.time.Clock;

import javax.sql.DataSource;

import io.github.tokitaari.omb.config.AfterRead;
import io.github.tokitaari.omb.config.BridgeRouteDefinition;
import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.EndpointType;
import io.github.tokitaari.omb.config.MessageFormat;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.config.RedeliveryPolicy;
import io.github.tokitaari.omb.config.ServiceBusConnection;
import io.github.tokitaari.omb.config.SmbConnection;
import io.github.tokitaari.omb.history.MessageHistory;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.camel.Exchange;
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
 * <p>Delivery is at-least-once. The bridge settles the source message only after the target
 * accepted it, or after the bridge moved it to the dead-letter endpoint. To settle is to acknowledge
 * (RabbitMQ), commit (IBM MQ, transacted session) or complete (Service Bus, peek-lock). Each route
 * uses a single consumer and retries in place, so the message order stays the same.
 *
 * <p>The bridge filters duplicates by source message id. It stores the id in the database when the
 * message is done, before it acknowledges the source. A duplicate can occur only if the process
 * stops after the target accepted the message, but before the bridge stored the id.
 */
public class BridgeRoutes extends RouteBuilder {

    private final OmbProperties properties;
    private final MessagingConnections connections;
    private final ServiceBusSender serviceBusSender;
    private final DataSource dataSource;
    private final MeterRegistry meterRegistry;
    private final Clock clock;
    private final RouteStateRepository routeStates;
    private final MessageHistory history;

    public BridgeRoutes(OmbProperties properties, MessagingConnections connections, ServiceBusSender serviceBusSender,
            DataSource dataSource, MeterRegistry meterRegistry, Clock clock, RouteStateRepository routeStates,
            MessageHistory history) {
        this.history = history;
        this.routeStates = routeStates;
        this.serviceBusSender = serviceBusSender;
        this.properties = properties;
        this.connections = connections;
        this.dataSource = dataSource;
        this.meterRegistry = meterRegistry;
        this.clock = clock;
    }

    @Override
    public void configure() {
        for (BridgeRouteDefinition route : properties.routes()) {
            configureRoute(route);
        }
    }

    private void configureRoute(BridgeRouteDefinition route) {
        if (route.source().type().isDirectory()) {
            // A new read lock for each build of the route: a changed route starts with an empty list.
            // Its poll strategy tells it when a poll starts, so that a waiting file stops only newer files of that poll.
            StableForReadLock<?> readLock = new StableForReadLock<>(route.source().effectiveStableFor());
            getCamelContext().getRegistry().bind(StableForReadLock.beanName(route.id()), readLock);
            getCamelContext().getRegistry().bind(StableForReadLock.pollStrategyBeanName(route.id()),
                    readLock.pollStrategy());
        }
        RouteDefinition definition = from(sourceUri(route.source(), route.id()))
                .routeId(route.id())
                // A route an operator stopped stays stopped after a restart.
                .autoStartup(!routeStates.isStopped(route.id()))
                .errorHandler(errorHandler(route));
        RouteHistory routeHistory = new RouteHistory(route, history);
        MessageErrors messageErrors = MessageErrors.of(route.redelivery().deadLetterImmediatelyOn());
        if (route.deadLetter() != null) {
            // Message errors go to the dead-letter endpoint immediately, as they arrived.
            definition.onException(Throwable.class)
                    .onWhen(exchange -> messageErrors.isMessageError(failure(exchange)))
                    .maximumRedeliveries(0)
                    .useOriginalMessage()
                    .end();
        }

        if (route.deadLetter() != null) {
            String deadLetterRoute = "direct:omb-dead-letter-" + route.id();
            // Failures here are not handled, so the source message is not acknowledged.
            ProcessorDefinition<?> deadLetter = from(deadLetterRoute)
                    .routeId(route.id() + "-dead-letter")
                    .errorHandler(noErrorHandler())
                    .log(LoggingLevel.WARN, "Moving message to dead letter after failure: ${exception.message}");
            DeadLetterDetails details = new DeadLetterDetails(route, meterRegistry, clock);
            deadLetter = deadLetter.process(details::addHeaders);
            deliver(deadLetter, asDeadLetterTarget(route.deadLetter()), route.id(), true);
            // Reached only when the dead-letter endpoint accepted the message.
            deadLetter.process(exchange -> details.count()).process(routeHistory::deadLettered);

            // Resending writes a dead letter back to the source; failures go back to the caller.
            ProcessorDefinition<?> resend = from(resendEndpoint(route.id()))
                    .routeId(route.id() + "-resend")
                    .errorHandler(noErrorHandler())
                    .process(exchange -> {
                        String fileName = exchange.getMessage().getHeader(DeadLetterDetails.FILE_NAME, String.class);
                        if (fileName != null) {
                            exchange.getMessage().setHeader(Exchange.FILE_NAME, fileName);
                        }
                        String sessionId = exchange.getMessage().getHeader(DeadLetterDetails.SESSION_ID, String.class);
                        if (sessionId != null) {
                            exchange.getMessage().setHeader(ServiceBusSender.SESSION_ID_HEADER, sessionId);
                        }
                    })
                    .removeHeaders(DeadLetterDetails.PREFIX + "*");
            deliver(resend, route.source(), route.id(), false);
            resend.process(routeHistory::resent);
        }

        JdbcMessageIdRepository processedIds = new JdbcMessageIdRepository(dataSource, route.id());
        processedIds.setCreateTableIfNotExists(false);
        ProcessorDefinition<?> pipeline = definition
                .process(routeHistory::received)
                .idempotentConsumer(sourceMessageId(), processedIds)
                // Store the id only after the message is done, so a crash never marks an undelivered message.
                .eager(false)
                .skipDuplicate(true);
        // A filter or transform that fails for a message is a message error: retrying cannot help.
        if (route.filter() != null && !route.filter().isBlank()) {
            pipeline = pipeline.filter(MessageErrorGuards.predicate(
                    getContext().resolveLanguage("simple").createPredicate(route.filter()), "filter"));
        }
        if (route.transform() != null && !route.transform().isBlank()) {
            pipeline = pipeline.transform(MessageErrorGuards.expression(
                    getContext().resolveLanguage("simple").createExpression(route.transform()), "transform"));
        }
        deliver(pipeline, route.target(), route.id(), false);
        pipeline.process(routeHistory::accepted);
        // After the blocks of the duplicate check and the filter. Thus this also runs for duplicates
        // and filtered messages.
        definition.process(routeHistory::finished);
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
                .onRedelivery(exchange -> {
                    DeadLetterDetails.recordRedelivery(exchange);
                    warnAboutMessageErrorWithoutDeadLetter(route, exchange);
                })
                .retryAttemptedLogLevel(LoggingLevel.WARN)
                .logExhausted(true);
        return builder;
    }

    private static Throwable failure(Exchange exchange) {
        Throwable failure = exchange.getException();
        return failure != null ? failure : exchange.getProperty(Exchange.EXCEPTION_CAUGHT, Throwable.class);
    }

    /** Without a dead-letter endpoint, a message error gets retries like each failure. Log one time for each message that this does not help. */
    private static void warnAboutMessageErrorWithoutDeadLetter(BridgeRouteDefinition route, Exchange exchange) {
        if (route.deadLetter() != null || exchange.getProperty(WARNED_PROPERTY) != null) {
            return;
        }
        Throwable failure = failure(exchange);
        if (MessageErrors.of(route.redelivery().deadLetterImmediatelyOn()).isMessageError(failure)) {
            exchange.setProperty(WARNED_PROPERTY, true);
            LOG.warn("Route {}: the message itself causes this failure, so retries cannot help. Give the route a"
                    + " dead-letter endpoint. Then the bridge parks such messages immediately. Failure: {}", route.id(), failure);
        }
    }

    private static final String WARNED_PROPERTY = "ombMessageErrorWarned";
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(BridgeRoutes.class);

    /** Camel endpoint that writes a dead letter of the route back to the route's source. */
    public static String resendEndpoint(String routeId) {
        return "direct:omb-resend-" + routeId;
    }

    /** The new id of a dead letter that the resend endpoint sent to the source, or null if it is not known. */
    public static String resentMessageId(Exchange exchange) {
        return exchange.getProperty(RouteHistory.RESENT_ID_PROPERTY, String.class);
    }

    /**
     * IBM MQ dead letters are always written in JMS format: with plain MQSTR, IBM MQ drops the
     * message properties that carry the failure details.
     */
    static EndpointDefinition asDeadLetterTarget(EndpointDefinition deadLetter) {
        if (deadLetter.type() != EndpointType.IBMMQ || deadLetter.messageFormat() == MessageFormat.JMS) {
            return deadLetter;
        }
        return new EndpointDefinition(deadLetter.type(), deadLetter.queue(), deadLetter.exchange(),
                deadLetter.routingKey(), MessageFormat.JMS, deadLetter.connection(), deadLetter.directory(),
                deadLetter.fileName(), deadLetter.afterRead(), deadLetter.stableFor(), deadLetter.retention(),
                deadLetter.topic(), deadLetter.subscription(), deadLetter.sessions());
    }

    /** IBM MQ gives the message a new id. Camel puts it into the header JMSMessageID, for the message history. */
    private static final String SENT_ID = "includeSentJMSMessageID=true";

    private void deliver(ProcessorDefinition<?> pipeline, EndpointDefinition target, String routeId, boolean deadLetter) {
        switch (target.type()) {
            case IBMMQ -> {
                String component = connections.ibmMq(target, properties).component();
                if (target.messageFormat() == MessageFormat.MQSTR) {
                    // targetClient=1 (MQ) omits the RFH2 header; a text message is written as MQSTR.
                    pipeline.setHeader(JmsConstants.JMS_DESTINATION_NAME,
                                    constant("queue:///" + target.queue() + "?targetClient=1"))
                            .to(component + ":queue:" + target.queue() + "?jmsMessageType=Text&" + SENT_ID);
                } else {
                    pipeline.to(component + ":queue:" + target.queue() + "?" + SENT_ID);
                }
            }
            case RABBITMQ -> {
                ReliableRabbitSender sender = connections.rabbit(target, properties).sender();
                pipeline.process(exchange -> sender.send(exchange, target.exchange(), target.publishRoutingKey()));
            }
            case SMB, SFTP -> {
                if (target.fileName() != null && !target.fileName().isBlank()) {
                    pipeline = pipeline.setHeader(Exchange.FILE_NAME, simple(target.fileName()));
                } else {
                    // Keep the source file name when the message came from a file, otherwise use a unique name.
                    pipeline = pipeline.process(exchange -> {
                        if (exchange.getMessage().getHeader(Exchange.FILE_NAME) == null) {
                            exchange.getMessage().setHeader(Exchange.FILE_NAME, DEFAULT_FILE_NAME
                                    .formatted(java.time.LocalDateTime.now().format(FILE_TIMESTAMP),
                                            exchange.getExchangeId()));
                        }
                    });
                }
                if (deadLetter) {
                    pipeline = pipeline.process(exchange -> exchange.getMessage().setHeader(Exchange.FILE_NAME,
                            deadLetterFileName(target.type(), exchange.getMessage().getHeader(Exchange.FILE_NAME, String.class))));
                }
                pipeline = pipeline.process(exchange -> {
                    String name = exchange.getMessage().getHeader(Exchange.FILE_NAME, String.class);
                    validateFileName(target.type(), name);
                    // Camel makes the temporary name from this header. It has the name of the source file, which
                    // the target can refuse.
                    exchange.getMessage().setHeader(Exchange.FILE_NAME_ONLY, name.substring(name.lastIndexOf('/') + 1));
                });
                // Written under a hidden temporary name and renamed when complete, so readers never see partial files.
                pipeline.to(fileUri(target) + "&tempPrefix=" + TEMP_PREFIX + "&fileExist=Override");
            }
            case SERVICEBUS -> {
                ServiceBusConnection connection = properties.servicebus().get(target.connection());
                Expression sourceId = sourceMessageId();
                // A dead letter is sent with its dead-letter id, the id under which it is listed, resent and deleted.
                pipeline.process(exchange -> {
                    String deadLetterId = exchange.getMessage().getHeader(DeadLetterDetails.ID, String.class);
                    serviceBusSender.send(exchange, connection, target,
                            deadLetterId != null ? deadLetterId : sourceId.evaluate(exchange, String.class), routeId);
                });
            }
        }
    }

    private static final String TEMP_PREFIX = ".omb-tmp-";

    /** Characters that SMB does not allow in names. A colon writes an alternate data stream without a warning. */
    private static final java.util.regex.Pattern INVALID_SMB_NAME = java.util.regex.Pattern.compile("[:*?\"<>|\\\\\\p{Cntrl}]");

    /** A backslash is a separator for some servers, so the name can leave the target directory. */
    private static final java.util.regex.Pattern INVALID_SFTP_NAME = java.util.regex.Pattern.compile("[\\\\\\p{Cntrl}]");

    /**
     * A dead letter must be directly in its directory and not hidden. The web UI and the retention do not
     * look into other folders. The file server must also accept the name. If not, the bridge tries to park
     * the message again and again. A character that is not possible becomes {@code %} and its bytes as
     * hexadecimal numbers. Thus two different names stay different, and no dead letter replaces another.
     */
    static String deadLetterFileName(EndpointType type, String fileName) {
        if (fileName == null) {
            return null;
        }
        boolean smb = type == EndpointType.SMB;
        boolean device = smb && RESERVED_SMB_NAME.matcher(fileName).matches();
        StringBuilder name = new StringBuilder();
        for (int i = 0; i < fileName.length(); i++) {
            char c = fileName.charAt(i);
            boolean first = i == 0 && (c == '.' || device);
            // Windows removes a dot or a space at the end of a name.
            boolean last = smb && i == fileName.length() - 1 && (c == '.' || c == ' ');
            // If not, the file "a%2Fb" gets the same name as "a/b".
            boolean number = c == '%' && i + 2 < fileName.length()
                    && isHexDigit(fileName.charAt(i + 1)) && isHexDigit(fileName.charAt(i + 2));
            if (first || last || number || c == '/' || c == '\\' || Character.isISOControl(c)
                    || smb && INVALID_SMB_NAME.matcher(String.valueOf(c)).matches()) {
                for (byte b : String.valueOf(c).getBytes(java.nio.charset.StandardCharsets.UTF_8)) {
                    name.append("%%%02X".formatted(b));
                }
            } else {
                name.append(c);
            }
        }
        return shorten(SHORTENED_NAME.matcher(name).replaceFirst("%7E$1"), fileName);
    }

    private static boolean isHexDigit(char c) {
        return c >= '0' && c <= '9' || c >= 'A' && c <= 'F' || c >= 'a' && c <= 'f';
    }

    /**
     * The end of a name from {@link #shorten}. Only a shortened name keeps this form. In all other names, the
     * {@code ~} is replaced. If not, a file with such a name replaces the dead letter with the shortened name.
     */
    private static final java.util.regex.Pattern SHORTENED_NAME = java.util.regex.Pattern.compile(
            "(?i)~([0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}(?:\\.[^.]{0,19})?)\\z");

    /** Most file servers permit 255 bytes. The temporary name is longer than the final name. */
    private static final int MAX_DEAD_LETTER_NAME = 255 - TEMP_PREFIX.length();

    /** Cuts a name that is too long. A hash of the original name keeps the names different. */
    private static String shorten(String name, String original) {
        if (bytes(name) <= MAX_DEAD_LETTER_NAME) {
            return name;
        }
        int dot = name.lastIndexOf('.');
        String extension = dot > 0 && bytes(name.substring(dot)) <= 20 ? name.substring(dot) : "";
        String end = "~" + java.util.UUID.nameUUIDFromBytes(original.getBytes(java.nio.charset.StandardCharsets.UTF_8))
                + extension;
        StringBuilder start = new StringBuilder();
        int left = MAX_DEAD_LETTER_NAME - bytes(end);
        for (int c : name.codePoints().toArray()) {
            left -= bytes(Character.toString(c));
            if (left < 0) {
                break;
            }
            start.appendCodePoint(c);
        }
        return start + end;
    }

    private static int bytes(String text) {
        return text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }

    static void validateSmbFileName(String fileName) {
        validateFileName(EndpointType.SMB, fileName);
    }

    static void validateFileName(EndpointType type, String fileName) {
        String target = type + " target file name";
        if (fileName == null || fileName.isBlank()) {
            throw new MessageErrorException(target + " is empty", null);
        }
        if (type == EndpointType.SFTP && INVALID_SFTP_NAME.matcher(fileName).find()) {
            throw new MessageErrorException(target + " '" + fileName
                    + "' contains a backslash or a control character", null);
        }
        if (type == EndpointType.SMB && INVALID_SMB_NAME.matcher(fileName).find()) {
            throw new MessageErrorException(target + " '" + fileName
                    + "' contains a character SMB does not allow (: * ? \" < > | \\ or control characters)."
                    + " In Spring configuration write Camel expressions as $simple{...} instead of ${...}.", null);
        }
        // The name can come from message data. It must stay in the target directory.
        if (fileName.startsWith("/")) {
            throw new MessageErrorException(target + " '" + fileName
                    + "' starts with '/'; it must be relative to the target directory", null);
        }
        for (String segment : fileName.split("/", -1)) {
            if (segment.isEmpty() || segment.equals(".") || segment.equals("..")) {
                throw new MessageErrorException(target + " '" + fileName
                        + "' contains an empty, '.' or '..' path part; it must stay inside the target directory", null);
            }
            if (segment.startsWith(TEMP_PREFIX)) {
                throw new MessageErrorException(target + " '" + fileName + "' starts with the prefix "
                        + TEMP_PREFIX + " that the bridge uses for files still being written", null);
            }
            if (type == EndpointType.SMB && RESERVED_SMB_NAME.matcher(segment).matches()) {
                throw new MessageErrorException(target + " '" + fileName
                        + "' uses a name Windows reserves for devices (CON, PRN, AUX, NUL, COM1-9, LPT1-9)", null);
            }
        }
    }

    /** Device names Windows file servers refuse, also with an extension (nul.txt). */
    private static final java.util.regex.Pattern RESERVED_SMB_NAME = java.util.regex.Pattern.compile(
            "(?i)(CON|PRN|AUX|NUL|COM[1-9]|LPT[1-9])(\\..*)?");

    private static final String DEFAULT_FILE_NAME = "%s-%s.msg";
    private static final java.time.format.DateTimeFormatter FILE_TIMESTAMP =
            java.time.format.DateTimeFormatter.ofPattern("yyyyMMdd-HHmmssSSS");

    private String fileUri(EndpointDefinition endpoint) {
        return endpoint.type() == EndpointType.SFTP
                ? SftpUri.of(properties.sftp().get(endpoint.connection()), endpoint, getCamelContext())
                : smbUri(endpoint);
    }

    private String smbUri(EndpointDefinition endpoint) {
        SmbConnection connection = properties.smb().get(endpoint.connection());
        String directory = endpoint.directory().replace('\\', '/').replaceAll("^/+|/+$", "");
        StringBuilder uri = new StringBuilder("smb:")
                .append(connection.host()).append(':').append(connection.port())
                .append('/').append(connection.share()).append('/').append(directory)
                .append("?username=RAW(").append(connection.username()).append(')')
                .append("&password=RAW(").append(connection.password()).append(')')
                .append("&smbConfig=#").append(SmbClientSettings.BEAN_NAME);
        if (connection.domain() != null && !connection.domain().isBlank()) {
            uri.append("&domain=RAW(").append(connection.domain()).append(')');
        }
        return uri.toString();
    }

    /** The key of the message for duplicate detection, see {@link SourceMessageIds}. */
    private static Expression sourceMessageId() {
        return new org.apache.camel.support.ExpressionAdapter() {
            @Override
            public Object evaluate(org.apache.camel.Exchange exchange) {
                return SourceMessageIds.key(exchange);
            }
        };
    }

    String sourceUri(EndpointDefinition source) {
        return sourceUri(source, null);
    }

    String sourceUri(EndpointDefinition source, String routeId) {
        return switch (source.type()) {
            // Transacted session (see IbmMqConfiguration) with a single consumer keeps order.
            case IBMMQ -> connections.ibmMq(source, properties).component() + ":queue:" + source.queue()
                    + "?concurrentConsumers=1&maxConcurrentConsumers=1";
            // Auto acknowledge after successful processing; prefetch 1 and one consumer keep order.
            // Unhandled failures are requeued rather than dropped. The consumer is exclusive. After a
            // broken link, the broker keeps the consumer of the dead connection until the heartbeat
            // timeout. That consumer can hold a message. The broker refuses the new consumer until
            // then, so the held message comes first.
            case RABBITMQ -> connections.rabbit(source, properties).component() + ":default?queues=" + source.queue()
                    + "&autoDeclare=false&concurrentConsumers=1&prefetchCount=1&exclusive=true"
                    + "&acknowledgeMode=AUTO&rejectAndDontRequeue=false";
            // The bridge reads only files that did not change for stable-for (default 1 s). Other files
            // can still be in upload. The timer of the bridge measures the time, not the clock of the
            // file server (see StableForReadLock). The bridge skips hidden files.
            // Oldest first, then by name, keeps the order. The bridge moves delivered files to .done/<day>/<hour> or deletes them.
            // A folder for each hour stays small: Samba renames into a folder with many files slowly.
            case SMB, SFTP -> fileUri(source)
                    + "&exclusiveReadLockStrategy=#" + StableForReadLock.beanName(routeId)
                    + "&pollStrategy=#" + StableForReadLock.pollStrategyBeanName(routeId)
                    + "&sortBy=file:modified;file:name&delay=1000"
                    + (source.type() == EndpointType.SFTP ? SFTP_RETRY : "")
                    + (source.afterRead() == AfterRead.DELETE ? "&delete=true" : "&move=" + DONE_MOVE);
            case SERVICEBUS -> serviceBusSourceUri(source);
        };
    }

    /**
     * Where an SMB or SFTP source moves a delivered file. Under .done, there is a folder for each day
     * (bridge time zone), with a folder for each hour. One date pattern gives both, so the hour always belongs to the day.
     */
    static final String DONE_MOVE = DoneRetention.DONE + "/${date:now:" + DoneRetention.DAY_PATTERN + "/HH}/${file:name}";

    /**
     * After two failed polls, an SFTP source tries again each 15 s. Many servers block a client that
     * signs in too often.
     */
    private static final String SFTP_RETRY =
            "&throwExceptionOnConnectFailed=true&backoffErrorThreshold=2&backoffMultiplier=15";

    /** Sessions a Service Bus source processes in parallel. */
    static final int SERVICE_BUS_SESSIONS = 8;

    /** How long the lock of a message in processing is renewed; long enough for any retry policy. */
    static final java.time.Duration SERVICE_BUS_LOCK_RENEWAL = java.time.Duration.ofDays(7);

    /**
     * Peek-lock: the bridge completes a message after the delivery (or after it parked the message
     * as dead letter). When the delivery failed, the bridge abandons the message, and Service Bus
     * delivers it again. The bridge renews the lock while the route retries. One message at a time
     * without prefetch keeps the order. With sessions, the bridge processes up to
     * {@value #SERVICE_BUS_SESSIONS} sessions in parallel, each one message at a time and in order.
     * Service Bus releases a session only after it was idle for a minute. Thus with only one session
     * at a time, one session stops all others.
     */
    private String serviceBusSourceUri(EndpointDefinition source) {
        ServiceBusConnection connection = properties.servicebus().get(source.connection());
        StringBuilder uri = new StringBuilder("azure-servicebus:");
        if (source.queue() != null) {
            uri.append(source.queue()).append("?serviceBusType=queue");
        } else {
            uri.append(source.topic()).append("?serviceBusType=topic&subscriptionName=").append(source.subscription());
        }
        uri.append("&serviceBusReceiveMode=PEEK_LOCK&maxConcurrentCalls=1&prefetchCount=0")
                .append("&maxAutoLockRenewDuration=").append(SERVICE_BUS_LOCK_RENEWAL.toMillis());
        if (Boolean.TRUE.equals(source.sessions())) {
            uri.append("&sessionEnabled=true&maxConcurrentSessions=").append(SERVICE_BUS_SESSIONS);
        }
        if (connection.usesEntraId()) {
            uri.append("&credentialType=AZURE_IDENTITY&fullyQualifiedNamespace=").append(connection.namespace());
        } else {
            uri.append("&connectionString=RAW(").append(connection.connectionString()).append(')');
        }
        return uri.toString();
    }
}
