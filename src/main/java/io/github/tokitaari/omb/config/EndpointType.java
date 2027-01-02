package io.github.tokitaari.omb.config;

/** Kinds of systems a bridge route can read from or write to. */
public enum EndpointType {
    IBMMQ,
    RABBITMQ,
    SMB,
    SFTP,
    SERVICEBUS;

    /** Whether the endpoint is a directory with files: each file is one message. */
    public boolean isDirectory() {
        return this == SMB || this == SFTP;
    }
}
