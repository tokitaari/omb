package io.github.tokitaari.omb.bridge;

import java.nio.charset.CharacterCodingException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;

import com.azure.core.amqp.exception.AmqpErrorCondition;
import com.azure.core.amqp.exception.AmqpException;
import com.azure.messaging.servicebus.ServiceBusException;
import com.azure.messaging.servicebus.ServiceBusFailureReason;
import com.ibm.mq.MQException;
import jakarta.jms.JMSException;
import org.apache.camel.InvalidPayloadException;
import org.apache.camel.NoTypeConversionAvailableException;
import org.apache.camel.TypeConversionException;

/**
 * Separates failures that the message itself causes (<em>message errors</em>) from failures of the
 * surroundings. A message error fails again on each retry, so the bridge parks the message
 * immediately. The bridge retries a broker that is down, a timeout, a missing queue or missing
 * access as configured.
 *
 * <p>Built in: {@link MessageErrorException} (filter, transform, SMB file name), failed body
 * conversions, and messages that are too large for the target. These are IBM MQ reasons 2030 and
 * 2031, RabbitMQ {@code larger than configured max size} and Service Bus {@code MESSAGE_SIZE_EXCEEDED}.
 * A route adds its own classes with {@code redelivery.dead-letter-immediately-on}. The full cause
 * chain counts, also the linked exception of a JMS exception.
 */
public final class MessageErrors {

    private static final List<Class<? extends Throwable>> BUILT_IN = List.of(MessageErrorException.class,
            TypeConversionException.class, NoTypeConversionAvailableException.class, InvalidPayloadException.class,
            CharacterCodingException.class);

    /** IBM MQ: the message is larger than the queue's or the queue manager's MAXMSGL. */
    private static final Set<Integer> MQ_TOO_LARGE = Set.of(2030, 2031);

    /** Texts of too-large failures that arrive only as text (MQ through the JMS client, RabbitMQ channel close). */
    private static final List<String> TOO_LARGE_TEXTS = List.of("MQRC_MSG_TOO_BIG_FOR_Q",
            "larger than configured max size");

    private final List<Class<?>> own;

    private MessageErrors(List<Class<?>> own) {
        this.own = own;
    }

    /** The built-in message errors, without the classes of a route. */
    public static MessageErrors builtIn() {
        return new MessageErrors(List.of());
    }

    /** The built-in message errors plus these classes (checked by RedeliveryPolicy) and their subclasses. */
    public static MessageErrors of(List<String> classNames) {
        List<Class<?>> classes = new ArrayList<>();
        for (String name : classNames) {
            try {
                classes.add(Class.forName(name.trim(), false, MessageErrors.class.getClassLoader()));
            } catch (ClassNotFoundException e) {
                throw new IllegalArgumentException("error class '" + name + "' not found", e);
            }
        }
        return new MessageErrors(List.copyOf(classes));
    }

    /** Whether the failure or one of its causes is a message error. */
    public boolean isMessageError(Throwable failure) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        List<Throwable> pending = new ArrayList<>();
        if (failure != null) {
            pending.add(failure);
        }
        while (!pending.isEmpty()) {
            Throwable t = pending.remove(pending.size() - 1);
            if (!seen.add(t)) {
                continue;
            }
            if (matches(t)) {
                return true;
            }
            if (t.getCause() != null) {
                pending.add(t.getCause());
            }
            if (t instanceof JMSException jms && jms.getLinkedException() != null) {
                pending.add(jms.getLinkedException());
            }
        }
        return false;
    }

    private boolean matches(Throwable t) {
        for (Class<? extends Throwable> type : BUILT_IN) {
            if (type.isInstance(t)) {
                return true;
            }
        }
        for (Class<?> type : own) {
            if (type.isInstance(t)) {
                return true;
            }
        }
        if (t instanceof MQException mq && MQ_TOO_LARGE.contains(mq.getReason())) {
            return true;
        }
        if (t instanceof ServiceBusException sb && sb.getReason() == ServiceBusFailureReason.MESSAGE_SIZE_EXCEEDED) {
            return true;
        }
        if (t instanceof AmqpException amqp && amqp.getErrorCondition() == AmqpErrorCondition.LINK_PAYLOAD_SIZE_EXCEEDED) {
            return true;
        }
        String text = t.getMessage();
        return text != null && TOO_LARGE_TEXTS.stream().anyMatch(text::contains);
    }
}
