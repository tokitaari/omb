package io.github.tokitaari.omb.config;

/** How messages are written to an IBM MQ queue. */
public enum MessageFormat {
    /** Plain string message (MQMD format {@code MQSTR}) without JMS header, readable by any MQ application. */
    MQSTR,
    /** JMS message with RFH2 header carrying JMS properties; for JMS consumers. */
    JMS
}
