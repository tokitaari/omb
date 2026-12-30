package io.github.tokitaari.omb.bridge;

import java.time.Clock;

import javax.sql.DataSource;

import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.history.MessageHistory;
import io.micrometer.core.instrument.MeterRegistry;

/** Builds the Camel routes for a (part of a) configuration, at start-up and when it changes. */
public class BridgeRoutesFactory {

    private final MessagingConnections connections;
    private final ServiceBusSender serviceBusSender;
    private final DataSource dataSource;
    private final MeterRegistry meterRegistry;
    private final Clock clock;
    private final RouteStateRepository routeStates;
    private final MessageHistory history;

    public BridgeRoutesFactory(MessagingConnections connections, ServiceBusSender serviceBusSender,
            DataSource dataSource, MeterRegistry meterRegistry, Clock clock, RouteStateRepository routeStates,
            MessageHistory history) {
        this.history = history;
        this.connections = connections;
        this.serviceBusSender = serviceBusSender;
        this.dataSource = dataSource;
        this.meterRegistry = meterRegistry;
        this.clock = clock;
        this.routeStates = routeStates;
    }

    /** Makes the Camel routes for the routes of this configuration. */
    public BridgeRoutes create(OmbProperties properties) {
        return new BridgeRoutes(properties, connections, serviceBusSender, dataSource, meterRegistry, clock, routeStates,
                history);
    }
}
