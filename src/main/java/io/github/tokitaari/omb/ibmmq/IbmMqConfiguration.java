package io.github.tokitaari.omb.ibmmq;

import com.ibm.msg.client.jakarta.wmq.WMQConstants;
import io.github.tokitaari.omb.config.IbmMqConnection;
import io.github.tokitaari.omb.config.TlsSettings;
import io.github.tokitaari.omb.tls.TlsCertificateMetrics;
import io.github.tokitaari.omb.tls.TlsContexts;
import org.springframework.beans.factory.ObjectProvider;
import com.ibm.mq.jakarta.jms.MQConnectionFactory;
import jakarta.jms.JMSException;
import org.apache.camel.component.jms.JmsComponent;
import org.springframework.jms.connection.CachingConnectionFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers the Camel component {@code ibmmq} backed by the IBM MQ JMS client: the default IBM MQ
 * connection, unless {@code omb.ibmmq.enabled} is {@code false}.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(IbmMqProperties.class)
@ConditionalOnProperty(prefix = "omb.ibmmq", name = "queue-manager")
@ConditionalOnBooleanProperty(name = "omb.ibmmq.enabled", matchIfMissing = true)
public class IbmMqConfiguration {

    static {
        useJavaCipherSuiteNames();
    }

    /**
     * By default, the IBM MQ client names cipher suites as the IBM Java runtime does. With other Java
     * runtimes (such as the Temurin of our image), it must use the standard Java names, for example
     * TLS_AES_256_GCM_SHA384. If not, TLS connections fail.
     */
    public static void useJavaCipherSuiteNames() {
        if (System.getProperty("com.ibm.mq.cfg.useIBMCipherMappings") == null) {
            System.setProperty("com.ibm.mq.cfg.useIBMCipherMappings", "false");
        }
    }

    /**
     * One shared, cached connection to the queue manager. Without a cache, each sent message opens
     * and closes its own MQ connection. This is slow. When connections opened and closed often, it
     * caused an internal race in the IBM MQ client (NullPointerException in JmsConnectionKeepAliveThread).
     */
    @Bean
    CachingConnectionFactory ibmMqConnectionFactory(IbmMqProperties properties,
            ObjectProvider<TlsCertificateMetrics> tlsMetrics) throws JMSException {
        IbmMqConnection.checkTls(properties.tls());
        tlsMetrics.ifAvailable(metrics -> metrics.register("ibmmq", "default", properties.tls()));
        return cachingConnectionFactory(mqConnectionFactory(properties.queueManager(), properties.channel(),
                properties.connName(), properties.user(), properties.password(), properties.tls()));
    }

    /** The cached connection factory the bridge uses for a queue manager (also for named connections). */
    public static CachingConnectionFactory cachingConnectionFactory(jakarta.jms.ConnectionFactory target) {
        CachingConnectionFactory caching = new CachingConnectionFactory(target);
        caching.setSessionCacheSize(10);
        caching.setReconnectOnException(true);
        return caching;
    }

    /**
     * An uncached client-mode connection factory; it connects only when a connection is created.
     * With TLS on, the channel must use a CipherSpec that matches the cipher suite.
     */
    public static MQConnectionFactory mqConnectionFactory(String queueManager, String channel, String connName,
            String user, String password, TlsSettings tls) throws JMSException {
        MQConnectionFactory factory = new MQConnectionFactory();
        factory.setTransportType(WMQConstants.WMQ_CM_CLIENT);
        factory.setQueueManager(queueManager);
        factory.setChannel(channel);
        factory.setConnectionNameList(connName);
        if (user != null && !user.isBlank()) {
            factory.setBooleanProperty(WMQConstants.USER_AUTHENTICATION_MQCSP, true);
            factory.setStringProperty(WMQConstants.USERID, user);
            factory.setStringProperty(WMQConstants.PASSWORD, password == null ? "" : password);
        }
        if (TlsSettings.on(tls)) {
            useJavaCipherSuiteNames();
            factory.setSSLCipherSuite(tls.cipherSuite());
            factory.setSSLSocketFactory(TlsContexts.socketFactory(tls));
            if (tls.peerName() != null && !tls.peerName().isBlank()) {
                factory.setSSLPeerName(tls.peerName());
            }
        }
        return factory;
    }

    @Bean("ibmmq")
    JmsComponent ibmMqComponent(CachingConnectionFactory ibmMqConnectionFactory) {
        return transactedComponent(ibmMqConnectionFactory);
    }

    /** Transacted sessions: a message is only removed from MQ when the route completes. */
    public static JmsComponent transactedComponent(jakarta.jms.ConnectionFactory connectionFactory) {
        return JmsComponent.jmsComponentTransacted(connectionFactory);
    }
}
