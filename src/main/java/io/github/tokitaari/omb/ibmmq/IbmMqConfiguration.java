package io.github.tokitaari.omb.ibmmq;

import com.ibm.msg.client.jakarta.wmq.WMQConstants;
import com.ibm.mq.jakarta.jms.MQConnectionFactory;
import jakarta.jms.JMSException;
import org.apache.camel.component.jms.JmsComponent;
import org.springframework.jms.connection.CachingConnectionFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers the Camel component {@code ibmmq} backed by the IBM MQ JMS client.
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(IbmMqProperties.class)
@ConditionalOnProperty(prefix = "omb.ibmmq", name = "queue-manager")
public class IbmMqConfiguration {

    /**
     * One shared, cached connection to the queue manager. Without caching, every message sent opens
     * and closes its own MQ connection, which is slow and, under churn, triggered an internal race in
     * the IBM MQ client (NullPointerException in JmsConnectionKeepAliveThread).
     */
    @Bean
    CachingConnectionFactory ibmMqConnectionFactory(IbmMqProperties properties) throws JMSException {
        return cachingConnectionFactory(mqConnectionFactory(properties.queueManager(), properties.channel(),
                properties.connName(), properties.user(), properties.password()));
    }

    /** The cached connection factory the bridge uses for a queue manager (also for named connections). */
    public static CachingConnectionFactory cachingConnectionFactory(jakarta.jms.ConnectionFactory target) {
        CachingConnectionFactory caching = new CachingConnectionFactory(target);
        caching.setSessionCacheSize(10);
        caching.setReconnectOnException(true);
        return caching;
    }

    /** An uncached client-mode connection factory; it connects only when a connection is created. */
    public static MQConnectionFactory mqConnectionFactory(String queueManager, String channel, String connName,
            String user, String password) throws JMSException {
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
