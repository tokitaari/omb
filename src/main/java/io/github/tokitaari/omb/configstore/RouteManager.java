package io.github.tokitaari.omb.configstore;

import java.util.Collection;
import java.util.List;
import java.util.Set;

import io.github.tokitaari.omb.bridge.BridgeRoutesFactory;
import io.github.tokitaari.omb.config.BridgeRouteDefinition;
import io.github.tokitaari.omb.config.OmbProperties;
import org.apache.camel.CamelContext;
import org.apache.camel.Route;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Puts a new configuration into operation without a restart. Only changed and removed routes are
 * stopped (messages in progress are finished first) and only added and changed routes are built
 * and started; all other routes keep running untouched. If a route cannot be built or started,
 * the previous routes are put back and the change fails as a whole.
 */
public class RouteManager {

    private static final Logger LOG = LoggerFactory.getLogger(RouteManager.class);

    /** Each bridge route consists of the main route and, with a dead-letter endpoint, two helper routes. */
    private static final List<String> SUFFIXES = List.of("", "-dead-letter", "-resend");

    private final CamelContext camel;
    private final BridgeRoutesFactory routesFactory;

    public RouteManager(CamelContext camel, BridgeRoutesFactory routesFactory) {
        this.camel = camel;
        this.routesFactory = routesFactory;
    }

    /**
     * Switches from {@code before} to {@code after} (both resolved).
     *
     * @throws ConfigApplyException if a route could not be started; the routes of {@code before} run again
     */
    public synchronized RouteChanges apply(OmbProperties before, OmbProperties after) {
        RouteChanges changes = RouteChanges.between(before, after);
        if (changes.isEmpty()) {
            return changes;
        }
        remove(changes.toStop());
        try {
            start(after, changes.toStart());
        } catch (Exception e) {
            String failed = failedRoute(e, changes.toStart());
            LOG.error("Could not start route(s) {}, restoring the previous configuration", changes.toStart(), e);
            try {
                remove(changes.toStart());
                start(before, changes.toStop());
            } catch (Exception restore) {
                e.addSuppressed(restore);
                LOG.error("Restoring the previous routes {} failed", changes.toStop(), restore);
                throw new ConfigApplyException("route '" + failed + "' could not be started (" + rootMessage(e)
                        + ") and restoring the previous routes failed (" + rootMessage(restore) + ")", e);
            }
            throw new ConfigApplyException("route '" + failed + "' could not be started: " + rootMessage(e)
                    + ". The previous configuration is active again.", e);
        }
        LOG.info("Configuration applied: {}", changes.describe());
        return changes;
    }

    private void start(OmbProperties config, Collection<String> ids) throws Exception {
        if (ids.isEmpty()) {
            return;
        }
        Set<String> wanted = Set.copyOf(ids);
        List<BridgeRouteDefinition> routes = config.routes().stream().filter(r -> wanted.contains(r.id())).toList();
        camel.addRoutes(routesFactory.create(new OmbProperties(routes, config.smb(), config.servicebus())));
    }

    /** Stops the main route first, so messages in progress can still reach the dead-letter route. */
    private void remove(Collection<String> ids) throws ConfigApplyException {
        for (String id : ids) {
            for (String suffix : SUFFIXES) {
                String routeId = id + suffix;
                if (camel.getRoute(routeId) == null) {
                    continue;
                }
                try {
                    camel.getRouteController().stopRoute(routeId);
                    camel.removeRoute(routeId);
                } catch (Exception e) {
                    throw new ConfigApplyException("route '" + routeId + "' could not be stopped: " + rootMessage(e), e);
                }
            }
        }
    }

    /** The bridge route the failure belongs to, as far as it can be told. */
    private String failedRoute(Exception e, List<String> candidates) {
        for (String id : candidates) {
            Route route = camel.getRoute(id);
            if (route == null || !camel.getRouteController().getRouteStatus(id).isStarted()) {
                return id;
            }
        }
        for (Throwable t = e; t != null; t = t.getCause()) {
            String message = String.valueOf(t.getMessage());
            for (String id : candidates) {
                if (message.contains(id)) {
                    return id;
                }
            }
        }
        return String.join("', '", candidates);
    }

    private static String rootMessage(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null && root.getCause() != root) {
            root = root.getCause();
        }
        return root.getMessage() == null ? root.getClass().getSimpleName() : root.getMessage();
    }
}
