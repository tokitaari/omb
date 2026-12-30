package io.github.tokitaari.omb.deadletter;

import io.github.tokitaari.omb.bridge.MessagingConnections;
import io.github.tokitaari.omb.config.ActiveConfiguration;
import org.apache.camel.ProducerTemplate;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Access to the dead letters of all routes. */
@Configuration(proxyBeanMethods = false)
public class DeadLetterConfiguration {

    @Bean
    DeadLetterService deadLetterService(ActiveConfiguration properties, ProducerTemplate producerTemplate,
            MessagingConnections messagingConnections, io.github.tokitaari.omb.history.MessageHistory messageHistory) {
        return new DeadLetterService(properties, producerTemplate, messagingConnections, messageHistory);
    }

    @Bean
    DeadLetterRetention deadLetterRetention(ActiveConfiguration properties, DeadLetterService deadLetterService,
            io.github.tokitaari.omb.ui.AuditLog auditLog, io.micrometer.core.instrument.MeterRegistry meterRegistry) {
        return new DeadLetterRetention(properties, deadLetterService, auditLog, meterRegistry,
                java.time.Clock.systemUTC());
    }
}
