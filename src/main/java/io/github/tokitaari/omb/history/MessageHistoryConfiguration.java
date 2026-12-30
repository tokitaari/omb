package io.github.tokitaari.omb.history;

import java.time.Clock;

import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** The message history: the writer, the search and the deletion of old records. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(MessageHistoryProperties.class)
public class MessageHistoryConfiguration {

    @Bean(destroyMethod = "close")
    MessageHistory messageHistory(JdbcTemplate jdbc, MessageHistoryProperties properties, MeterRegistry meters) {
        return new MessageHistory(jdbc, properties, meters, Clock.systemUTC());
    }

    @Bean
    MessageHistorySearch messageHistorySearch(JdbcTemplate jdbc) {
        return new MessageHistorySearch(jdbc);
    }

    @Bean
    MessageHistoryCleanup messageHistoryCleanup(JdbcTemplate jdbc, MessageHistoryProperties properties) {
        return new MessageHistoryCleanup(jdbc, properties, Clock.systemUTC());
    }
}
