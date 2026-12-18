package io.github.tokitaari.omb.config;

/**
 * One bridge route: messages flow from {@code source} through the optional {@code filter} and
 * {@code transform} to {@code target}.
 *
 * @param id         unique route id, used in logs and metrics
 * @param source     where messages are consumed
 * @param target     where messages are delivered
 * @param filter     optional Camel Simple predicate; messages that do not match are consumed and dropped
 * @param transform  optional Camel Simple expression producing the new message body
 * @param redelivery retry policy; defaults to retrying forever
 * @param deadLetter where messages go after the last retry; required unless retrying forever
 */
public record BridgeRouteDefinition(
        String id,
        EndpointDefinition source,
        EndpointDefinition target,
        String filter,
        String transform,
        RedeliveryPolicy redelivery,
        EndpointDefinition deadLetter) {

    public BridgeRouteDefinition {
        if (EndpointDefinition.isBlank(id)) {
            throw new IllegalArgumentException("route id is required");
        }
        // Ids appear in URLs, metric labels and Camel endpoint names.
        if (!id.matches("[A-Za-z0-9._-]{1,100}")) {
            throw new IllegalArgumentException("route id '" + id
                    + "' may only contain letters, digits, '.', '_' and '-' (at most 100 characters)");
        }
        if (source == null) {
            throw new IllegalArgumentException("route '" + id + "' requires a source");
        }
        if (target == null) {
            throw new IllegalArgumentException("route '" + id + "' requires a target");
        }
        if (source.type() == EndpointType.RABBITMQ && EndpointDefinition.isBlank(source.queue())) {
            throw new IllegalArgumentException("route '" + id + "': rabbitmq source requires a queue");
        }
        if (source.type() == EndpointType.SERVICEBUS && !EndpointDefinition.isBlank(source.topic())
                && EndpointDefinition.isBlank(source.subscription())) {
            throw new IllegalArgumentException("route '" + id + "': servicebus topic source requires a subscription");
        }
        for (EndpointDefinition writer : new EndpointDefinition[] {target, deadLetter}) {
            if (writer != null && writer.stableFor() != null) {
                throw new IllegalArgumentException("route '" + id + "': stable-for applies only to the source");
            }
            if (writer != null && writer.doneRetention() != null) {
                throw new IllegalArgumentException("route '" + id + "': done-retention applies only to the source");
            }
            if (writer != null && !EndpointDefinition.isBlank(writer.subscription())) {
                throw new IllegalArgumentException("route '" + id + "': subscription applies only to the source");
            }
        }
        for (EndpointDefinition endpoint : new EndpointDefinition[] {source, target}) {
            if (endpoint.retention() != null) {
                throw new IllegalArgumentException("route '" + id + "': retention applies only to the dead-letter endpoint");
            }
        }
        if (deadLetter != null && deadLetter.type() == EndpointType.SERVICEBUS
                && (EndpointDefinition.isBlank(deadLetter.queue()) || Boolean.TRUE.equals(deadLetter.sessions()))) {
            throw new IllegalArgumentException("route '" + id + "': a servicebus dead-letter endpoint must be a queue"
                    + " without sessions, so dead letters can be listed, resent and deleted");
        }
        redelivery = redelivery == null ? RedeliveryPolicy.DEFAULT : redelivery;
        if (!redelivery.retriesForever() && deadLetter == null) {
            throw new IllegalArgumentException("route '" + id
                    + "': a finite max-redeliveries requires a dead-letter endpoint, otherwise messages would be lost");
        }
    }
}
