package io.github.tokitaari.omb.bridge;

import java.time.Clock;

import javax.sql.DataSource;

import io.github.tokitaari.omb.config.OmbProperties;
import io.micrometer.core.instrument.MeterRegistry;

/** Builds the Camel routes for a (part of a) configuration, at start-up and when it changes. */
public class BridgeRoutesFactory {

    private final ReliableRabbitSender rabbitSender;
    private final ServiceBusSender serviceBusSender;
    private final DataSource dataSource;
    private final MeterRegistry meterRegistry;
    private final Clock clock;
    private final RouteStateRepository routeStates;

    public BridgeRoutesFactory(ReliableRabbitSender rabbitSender, ServiceBusSender serviceBusSender,
            DataSource dataSource, MeterRegistry meterRegistry, Clock clock, RouteStateRepository routeStates) {
        this.rabbitSender = rabbitSender;
        this.serviceBusSender = serviceBusSender;
        this.dataSource = dataSource;
        this.meterRegistry = meterRegistry;
        this.clock = clock;
        this.routeStates = routeStates;
    }

    public BridgeRoutes create(OmbProperties properties) {
        return new BridgeRoutes(properties, rabbitSender, serviceBusSender, dataSource, meterRegistry, clock, routeStates);
    }
}
