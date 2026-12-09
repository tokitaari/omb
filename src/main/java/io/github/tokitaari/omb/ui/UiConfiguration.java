package io.github.tokitaari.omb.ui;

import io.github.tokitaari.omb.bridge.RouteStateRepository;
import io.github.tokitaari.omb.config.ActiveConfiguration;
import io.micrometer.core.instrument.MeterRegistry;
import org.apache.camel.CamelContext;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.health.actuate.endpoint.HealthEndpoint;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/** Services behind the web UI. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(UiProperties.class)
public class UiConfiguration {

    @Bean
    AuditLog auditLog(JdbcTemplate jdbcTemplate) {
        return new AuditLog(jdbcTemplate);
    }

    @Bean
    AuthenticationAuditListener authenticationAuditListener(AuditLog auditLog) {
        return new AuthenticationAuditListener(auditLog);
    }

    @Bean
    RouteControl routeControl(CamelContext camelContext, RouteStateRepository routeStateRepository,
            ActiveConfiguration properties) {
        return new RouteControl(camelContext, routeStateRepository, properties);
    }

    @Bean
    RouteOverview routeOverview(ActiveConfiguration properties, CamelContext camelContext, MeterRegistry meterRegistry,
            HealthEndpoint healthEndpoint) {
        return new RouteOverview(properties, camelContext, meterRegistry, healthEndpoint);
    }

    @Bean("smb")
    SmbHealthIndicator smbHealthIndicator(ActiveConfiguration properties) {
        return new SmbHealthIndicator(() -> properties.get().smb());
    }
}
