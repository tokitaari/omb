package io.github.tokitaari.omb.ui;

import io.github.tokitaari.omb.bridge.RouteStateRepository;
import java.util.function.Supplier;

import io.github.tokitaari.omb.config.OmbProperties;
import org.apache.camel.CamelContext;

/** Stops and starts bridge routes and remembers the choice across restarts. */
public class RouteControl {

    private final CamelContext camel;
    private final RouteStateRepository states;
    private final Supplier<OmbProperties> properties;

    public RouteControl(CamelContext camel, RouteStateRepository states, Supplier<OmbProperties> properties) {
        this.camel = camel;
        this.states = states;
        this.properties = properties;
    }

    /** Stops consuming; messages already in progress are finished first. */
    public void stop(String routeId, String username) throws Exception {
        checkRoute(routeId);
        camel.getRouteController().stopRoute(routeId);
        states.save(routeId, true, username);
    }

    /** Starts the route again, and stores that it is not stopped. */
    public void start(String routeId, String username) throws Exception {
        checkRoute(routeId);
        camel.getRouteController().startRoute(routeId);
        states.save(routeId, false, username);
    }

    private void checkRoute(String routeId) {
        if (properties.get().routes().stream().noneMatch(r -> r.id().equals(routeId))) {
            throw new IllegalArgumentException("unknown route " + routeId);
        }
    }
}
