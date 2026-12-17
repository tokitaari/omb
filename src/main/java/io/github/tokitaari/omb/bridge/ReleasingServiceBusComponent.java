package io.github.tokitaari.omb.bridge;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Map;

import com.azure.messaging.servicebus.ServiceBusErrorContext;
import com.azure.messaging.servicebus.ServiceBusProcessorClient;
import com.azure.messaging.servicebus.ServiceBusReceivedMessageContext;
import com.azure.messaging.servicebus.models.ServiceBusReceiveMode;
import org.apache.camel.Endpoint;
import org.apache.camel.Processor;
import org.apache.camel.ShutdownRunningTask;
import org.apache.camel.component.azure.servicebus.ServiceBusComponent;
import org.apache.camel.component.azure.servicebus.ServiceBusComponentConfigurer;
import org.apache.camel.component.azure.servicebus.ServiceBusConfiguration;
import org.apache.camel.component.azure.servicebus.ServiceBusConsumer;
import org.apache.camel.component.azure.servicebus.ServiceBusEndpoint;
import org.apache.camel.component.azure.servicebus.ServiceBusEndpointConfigurer;
import org.apache.camel.spi.PropertyConfigurer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The Service Bus component of Camel 4.24, with one change: a message that a route receives while
 * it stops goes back to Service Bus at once.
 * <p>
 * During a graceful stop, Camel keeps the client open, so that the messages in work can still be
 * completed. Camel holds a message that Service Bus delivers in this time, without routing it, and
 * does not settle it: Service Bus gives it again only when its lock expires (60 s by default). Without
 * sessions, newer messages pass it then (load test T-213). Here such a message is given back
 * (abandoned) at once and then held, as Camel does, so that the client does not get the next message
 * before it closes. Its delivery count goes up by one.
 * <p>
 * Camel gives no way to change this, and its classes and those of the Azure SDK that are involved
 * are final or private. So the consumer makes the processor client itself, with a message handler
 * that checks for the stop first and then calls the private {@code processMessage} of Camel. The
 * reflection is checked when the class loads, and {@code ServiceBusStopReleaseIT} (T-218) tests the
 * behaviour, so a Camel upgrade that changes these internals fails the build. Remove this class when
 * Camel settles the held messages itself.
 * <p>
 * Registered as the bean {@code azure-servicebus}, so all {@code azure-servicebus:} URIs use it.
 */
public class ReleasingServiceBusComponent extends ServiceBusComponent {

    private static final Logger LOG = LoggerFactory.getLogger(ReleasingServiceBusComponent.class);
    /** The longest time a given-back message is held, if the client does not close. */
    private static final long MAX_HOLD_MILLIS = 300_000;

    private static final Method PROCESS_MESSAGE;
    private static final Method PROCESS_ERROR;
    private static final Field CLIENT_CLOSEABLE;

    static {
        try {
            PROCESS_MESSAGE = ServiceBusConsumer.class.getDeclaredMethod("processMessage",
                    ServiceBusReceivedMessageContext.class);
            PROCESS_ERROR = ServiceBusConsumer.class.getDeclaredMethod("processError", ServiceBusErrorContext.class);
            CLIENT_CLOSEABLE = ServiceBusConsumer.class.getDeclaredField("clientCloseable");
            PROCESS_MESSAGE.setAccessible(true);
            PROCESS_ERROR.setAccessible(true);
            CLIENT_CLOSEABLE.setAccessible(true);
        } catch (ReflectiveOperationException | RuntimeException e) {
            throw new ExceptionInInitializerError("The Service Bus consumer of this Camel version is not the one"
                    + " ReleasingServiceBusComponent was made for: " + e);
        }
    }

    // The generated configurers of Camel set the URI options, as for the original component.
    private final PropertyConfigurer endpointConfigurer = new ServiceBusEndpointConfigurer();
    private final PropertyConfigurer componentConfigurer = new ServiceBusComponentConfigurer();

    @Override
    public PropertyConfigurer getEndpointPropertyConfigurer() {
        return endpointConfigurer;
    }

    @Override
    public PropertyConfigurer getComponentPropertyConfigurer() {
        return componentConfigurer;
    }

    @Override
    protected Endpoint createEndpoint(String uri, String remaining, Map<String, Object> parameters) throws Exception {
        ServiceBusEndpoint endpoint = (ServiceBusEndpoint) super.createEndpoint(uri, remaining, parameters);
        return new ReleasingEndpoint(uri, this, endpoint.getConfiguration());
    }

    static final class ReleasingEndpoint extends ServiceBusEndpoint {

        ReleasingEndpoint(String uri, ServiceBusComponent component, ServiceBusConfiguration configuration) {
            super(uri, component, configuration);
        }

        @Override
        public org.apache.camel.Consumer createConsumer(Processor processor) throws Exception {
            ReleasingConsumer consumer = new ReleasingConsumer(this, processor);
            configureConsumer(consumer);
            return consumer;
        }
    }

    static final class ReleasingConsumer extends ServiceBusConsumer {

        private volatile boolean stopping;
        private volatile ServiceBusProcessorClient ownClient;

        ReleasingConsumer(ServiceBusEndpoint endpoint, Processor processor) {
            super(endpoint, processor);
        }

        @Override
        protected void doStart() throws Exception {
            stopping = false;
            ServiceBusConfiguration configuration = getConfiguration();
            if (configuration.getProcessorClient() != null
                    || configuration.getServiceBusReceiveMode() != ServiceBusReceiveMode.PEEK_LOCK) {
                ownClient = null;
                super.doStart();
                return;
            }
            // Camel starts a client that it is given; it then counts it as not its own (clientCloseable false),
            // which is set back below, so that Camel keeps it open for a graceful stop and closes it at the end.
            ServiceBusProcessorClient client = Boolean.TRUE.equals(configuration.isSessionEnabled())
                    ? getEndpoint().getServiceBusClientFactory().createServiceBusSessionProcessorClient(configuration,
                            this::handle, this::error)
                    : getEndpoint().getServiceBusClientFactory().createServiceBusProcessorClient(configuration,
                            this::handle, this::error);
            ownClient = client;
            configuration.setProcessorClient(client);
            try {
                super.doStart();
            } finally {
                configuration.setProcessorClient(null);
                CLIENT_CLOSEABLE.setBoolean(this, true);
            }
        }

        @Override
        public boolean deferShutdown(ShutdownRunningTask shutdownRunningTask) {
            stopping = true;
            return super.deferShutdown(shutdownRunningTask);
        }

        @Override
        protected void doStop() throws Exception {
            stopping = true;
            super.doStop();
        }

        private void handle(ServiceBusReceivedMessageContext context) {
            if (!stopping) {
                invoke(PROCESS_MESSAGE, context);
                return;
            }
            String id = context.getMessage().getMessageId();
            try {
                context.abandon();
                LOG.info("Gave back Service Bus message {}: it arrived while the route stops", id);
            } catch (RuntimeException e) {
                LOG.warn("Cannot give back Service Bus message {}, which arrived while the route stops: {}."
                        + " Service Bus gives it again when its lock expires.", id, e.getMessage());
            }
            // Return only when the client closes: on return, the client gets the next message.
            long until = System.currentTimeMillis() + MAX_HOLD_MILLIS;
            ServiceBusProcessorClient client = ownClient;
            while (client != null && client.isRunning() && System.currentTimeMillis() < until) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }

        private void error(ServiceBusErrorContext context) {
            invoke(PROCESS_ERROR, context);
        }

        private void invoke(Method method, Object argument) {
            try {
                method.invoke(this, argument);
            } catch (InvocationTargetException e) {
                if (e.getCause() instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (e.getCause() instanceof Error error) {
                    throw error;
                }
                throw new IllegalStateException(e.getCause());
            } catch (IllegalAccessException e) {
                throw new IllegalStateException(e);
            }
        }
    }
}
