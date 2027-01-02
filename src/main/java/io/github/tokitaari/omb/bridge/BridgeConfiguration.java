package io.github.tokitaari.omb.bridge;

import java.time.Clock;
import java.time.Duration;

import javax.sql.DataSource;

import io.github.tokitaari.omb.config.ActiveConfiguration;
import io.github.tokitaari.omb.config.DefaultConnections;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.tls.TlsCertificateMetrics;
import io.micrometer.core.instrument.MeterRegistry;
import org.springframework.amqp.rabbit.connection.ConnectionFactory;
import org.apache.camel.CamelContext;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

/** Wires the configured bridge routes into Camel. */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(OmbProperties.class)
public class BridgeConfiguration {

    @Bean
    ReliableRabbitSender reliableRabbitSender(ConnectionFactory connectionFactory,
            @Value("${omb.rabbitmq.confirm-timeout:10s}") Duration confirmTimeout) {
        return MessagingConnections.sender(connectionFactory, confirmTimeout);
    }

    /** The default and the named RabbitMQ and IBM MQ connections. */
    @Bean
    MessagingConnections messagingConnections(CamelContext camelContext, ConnectionFactory connectionFactory,
            ReliableRabbitSender reliableRabbitSender,
            @Qualifier("ibmMqConnectionFactory") ObjectProvider<jakarta.jms.ConnectionFactory> ibmMqConnectionFactory,
            @Value("${omb.rabbitmq.confirm-timeout:10s}") Duration confirmTimeout,
            ObjectProvider<TlsCertificateMetrics> tlsCertificateMetrics, Environment environment,
            @Value("${spring.rabbitmq.requested-heartbeat:15s}") Duration heartbeat) {
        // Named connections use the same heartbeat as the default connection.
        return new MessagingConnections(camelContext, connectionFactory, reliableRabbitSender,
                ibmMqConnectionFactory.getIfAvailable(), confirmTimeout, tlsCertificateMetrics.getIfAvailable(),
                DefaultConnections.of(environment), heartbeat);
    }

    /** Compares the clock of the bridge with each SMB file server and warns about a difference. */
    @Bean
    SmbClockCheck smbClockCheck(ActiveConfiguration properties, MeterRegistry meterRegistry,
            @Value("${omb.smb-clock-check.tolerance:60s}") java.time.Duration tolerance) {
        return new SmbClockCheck(() -> properties.get().smb(), meterRegistry, tolerance);
    }

    /** Deletes old moved files of SMB sources with a done-retention. */
    @Bean
    DoneRetention doneRetention(ActiveConfiguration properties, io.github.tokitaari.omb.ui.AuditLog auditLog,
            MeterRegistry meterRegistry) {
        return new DoneRetention(properties, auditLog, meterRegistry, Clock.systemDefaultZone());
    }

    @Bean(destroyMethod = "close")
    ServiceBusSender serviceBusSender() {
        return new ServiceBusSender();
    }

    @Bean
    BridgeRoutesFactory bridgeRoutesFactory(MessagingConnections messagingConnections, ServiceBusSender serviceBusSender,
            DataSource dataSource, MeterRegistry meterRegistry, RouteStateRepository routeStateRepository,
            io.github.tokitaari.omb.history.MessageHistory messageHistory) {
        return new BridgeRoutesFactory(messagingConnections, serviceBusSender, dataSource, meterRegistry, Clock.systemUTC(),
                routeStateRepository, messageHistory);
    }

    /** The routes of the configuration that is active at start-up; later changes go through the RouteManager. */
    @Bean
    BridgeRoutes bridgeRoutes(BridgeRoutesFactory factory, ActiveConfiguration activeConfiguration) {
        return factory.create(activeConfiguration.get());
    }

    /** The SMB client settings of all SMB endpoints, see {@link SmbClientSettings}. */
    @Bean(SmbClientSettings.BEAN_NAME)
    com.hierynomus.smbj.SmbConfig ombSmbConfig() {
        return SmbClientSettings.smbConfig();
    }

    /** The SFTP component for all {@code mina-sftp:} URIs: it keeps absolute paths, see {@link AbsolutePathSftpComponent}. */
    @Bean("mina-sftp")
    AbsolutePathSftpComponent absolutePathSftpComponent() {
        return new AbsolutePathSftpComponent();
    }

    /**
     * The Service Bus component of all {@code azure-servicebus:} URIs: gives back a message that
     * arrives while a route stops, see {@link ReleasingServiceBusComponent}.
     */
    @Bean("azure-servicebus")
    ReleasingServiceBusComponent releasingServiceBusComponent() {
        return new ReleasingServiceBusComponent();
    }

    @Bean
    RouteStateRepository routeStateRepository(JdbcTemplate jdbcTemplate) {
        return new RouteStateRepository(jdbcTemplate);
    }
}
