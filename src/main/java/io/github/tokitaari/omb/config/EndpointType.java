package io.github.tokitaari.omb.config;

/** Kinds of systems a bridge route can read from or write to. */
public enum EndpointType {
    IBMMQ,
    RABBITMQ,
    SMB,
    SERVICEBUS
}
