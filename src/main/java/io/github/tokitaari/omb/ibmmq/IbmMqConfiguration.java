package io.github.tokitaari.omb.ibmmq;

import com.ibm.msg.client.jakarta.wmq.WMQConstants;
import com.ibm.mq.jakarta.jms.MQConnectionFactory;
import jakarta.jms.JMSException;
import org.apache.camel.component.jms.JmsComponent;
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

    @Bean
    MQConnectionFactory ibmMqConnectionFactory(IbmMqProperties properties) throws JMSException {
        MQConnectionFactory factory = new MQConnectionFactory();
        factory.setTransportType(WMQConstants.WMQ_CM_CLIENT);
        factory.setQueueManager(properties.queueManager());
        factory.setChannel(properties.channel());
        factory.setConnectionNameList(properties.connName());
        if (properties.user() != null && !properties.user().isBlank()) {
            factory.setBooleanProperty(WMQConstants.USER_AUTHENTICATION_MQCSP, true);
            factory.setStringProperty(WMQConstants.USERID, properties.user());
            factory.setStringProperty(WMQConstants.PASSWORD, properties.password());
        }
        return factory;
    }

    @Bean("ibmmq")
    JmsComponent ibmMqComponent(MQConnectionFactory ibmMqConnectionFactory) {
        // Transacted sessions: a message is only removed from MQ when the route completes.
        return JmsComponent.jmsComponentTransacted(ibmMqConnectionFactory);
    }
}
