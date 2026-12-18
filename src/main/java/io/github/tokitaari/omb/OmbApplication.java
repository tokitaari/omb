package io.github.tokitaari.omb;

import io.github.tokitaari.omb.ibmmq.IbmMqConfiguration;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** Starts Open Message Bridge as a Spring Boot application. */
@SpringBootApplication
public class OmbApplication {

    /** Starts the bridge. */
    public static void main(String[] args) {
        // Before any IBM MQ class reads it: standard Java cipher suite names for TLS.
        IbmMqConfiguration.useJavaCipherSuiteNames();
        SpringApplication.run(OmbApplication.class, args);
    }
}
