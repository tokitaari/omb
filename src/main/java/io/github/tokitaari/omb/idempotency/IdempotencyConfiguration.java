package io.github.tokitaari.omb.idempotency;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Persistent duplicate detection: tables in db/migration (Flyway), periodic cleanup of old ids. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@EnableConfigurationProperties(IdempotencyProperties.class)
public class IdempotencyConfiguration {

    @Bean
    ProcessedIdCleanup processedIdCleanup(JdbcTemplate jdbc, IdempotencyProperties properties) {
        return new ProcessedIdCleanup(jdbc, properties);
    }
}
