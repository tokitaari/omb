package io.github.tokitaari.omb.bridge;

import org.apache.camel.CamelContext;
import org.apache.camel.Exchange;
import org.apache.camel.Expression;
import org.apache.camel.Predicate;

/**
 * Wraps the route's filter and transform so that a failure while evaluating them for a message
 * becomes a {@link MessageErrorException}: the expression is fixed, so it fails the same way on
 * every retry.
 */
final class MessageErrorGuards {

    private MessageErrorGuards() {
    }

    static Predicate predicate(Predicate inner, String what) {
        return new Predicate() {
            @Override
            public boolean matches(Exchange exchange) {
                try {
                    boolean result = inner.matches(exchange);
                    rethrowSetException(exchange, what);
                    return result;
                } catch (MessageErrorException e) {
                    throw e;
                } catch (RuntimeException e) {
                    throw failed(what, e);
                }
            }

            @Override
            public void init(CamelContext context) {
                inner.init(context);
            }

            @Override
            public String toString() {
                return inner.toString();
            }
        };
    }

    static Expression expression(Expression inner, String what) {
        return new Expression() {
            @Override
            public <T> T evaluate(Exchange exchange, Class<T> type) {
                try {
                    T result = inner.evaluate(exchange, type);
                    rethrowSetException(exchange, what);
                    return result;
                } catch (MessageErrorException e) {
                    throw e;
                } catch (RuntimeException e) {
                    throw failed(what, e);
                }
            }

            @Override
            public void init(CamelContext context) {
                inner.init(context);
            }

            @Override
            public String toString() {
                return inner.toString();
            }
        };
    }

    /** Some expressions report a failure on the exchange instead of throwing. */
    private static void rethrowSetException(Exchange exchange, String what) {
        Exception failure = exchange.getException();
        if (failure != null) {
            exchange.setException(null);
            throw failed(what, failure);
        }
    }

    private static MessageErrorException failed(String what, Exception cause) {
        return new MessageErrorException("the " + what + " failed for this message: " + cause.getMessage(), cause);
    }
}
