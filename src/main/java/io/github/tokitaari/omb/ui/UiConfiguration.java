package io.github.tokitaari.omb.ui;

import java.util.Map;

import io.github.tokitaari.omb.bridge.RouteStateRepository;
import io.github.tokitaari.omb.config.ActiveConfiguration;
import io.github.tokitaari.omb.config.TlsSettings;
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
    AuthenticationAuditListener authenticationAuditListener(AuditLog auditLog, LoginThrottle loginThrottle) {
        return new AuthenticationAuditListener(auditLog, loginThrottle);
    }

    @Bean
    RouteControl routeControl(CamelContext camelContext, RouteStateRepository routeStateRepository,
            ActiveConfiguration properties) {
        return new RouteControl(camelContext, routeStateRepository, properties);
    }

    @Bean
    RouteOverview routeOverview(ActiveConfiguration properties, CamelContext camelContext, MeterRegistry meterRegistry,
            HealthEndpoint healthEndpoint, org.springframework.core.env.Environment environment) {
        Map<String, TlsSettings> defaultTls = new java.util.LinkedHashMap<>();
        org.springframework.boot.context.properties.bind.Binder binder =
                org.springframework.boot.context.properties.bind.Binder.get(environment);
        binder.bind("omb.rabbitmq.tls", TlsSettings.class).ifBound(tls -> defaultTls.put("rabbitmq:default", tls));
        binder.bind("omb.ibmmq.tls", TlsSettings.class).ifBound(tls -> defaultTls.put("ibmmq:default", tls));
        return new RouteOverview(properties, camelContext, meterRegistry, healthEndpoint, defaultTls);
    }

    @Bean("sftp")
    SftpHealthIndicator sftpHealthIndicator(ActiveConfiguration properties) {
        return new SftpHealthIndicator(() -> properties.get().sftp());
    }

    @Bean("smb")
    SmbHealthIndicator smbHealthIndicator(ActiveConfiguration properties,
            org.springframework.beans.factory.ObjectProvider<io.github.tokitaari.omb.bridge.SmbClockCheck> clockCheck) {
        io.github.tokitaari.omb.bridge.SmbClockCheck check = clockCheck.getIfAvailable();
        return new SmbHealthIndicator(() -> properties.get().smb(), check == null ? name -> null : check::warning);
    }

    /** The named RabbitMQ connections that routes use; part of readiness. */
    @Bean("rabbitConnections")
    NamedConnectionsHealthIndicator rabbitConnectionsHealthIndicator(ActiveConfiguration properties,
            io.github.tokitaari.omb.bridge.MessagingConnections messagingConnections) {
        return new NamedConnectionsHealthIndicator(properties, messagingConnections,
                io.github.tokitaari.omb.config.EndpointType.RABBITMQ);
    }

    /** The named IBM MQ connections that routes use; part of readiness. */
    @Bean("ibmmqConnections")
    NamedConnectionsHealthIndicator ibmMqConnectionsHealthIndicator(ActiveConfiguration properties,
            io.github.tokitaari.omb.bridge.MessagingConnections messagingConnections) {
        return new NamedConnectionsHealthIndicator(properties, messagingConnections,
                io.github.tokitaari.omb.config.EndpointType.IBMMQ);
    }
}
