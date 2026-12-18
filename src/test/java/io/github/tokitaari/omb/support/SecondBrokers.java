package io.github.tokitaari.omb.support;

import java.time.Duration;
import java.util.List;

import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * A second RabbitMQ broker and a second IBM MQ queue manager ({@code QM2}), for tests of named
 * connections. The images are the same as in {@link TestInfrastructure}. They start one time for
 * each JVM, at the first use.
 */
public final class SecondBrokers {

    public static final RabbitMQContainer RABBITMQ_2 =
            new RabbitMQContainer(DockerImageName.parse("rabbitmq:4.4.1-management"));

    @SuppressWarnings("resource")
    public static final GenericContainer<?> IBM_MQ_2 =
            new GenericContainer<>(DockerImageName.parse("icr.io/ibm-messaging/mq:10.0.1.0-r2"))
                    .withEnv("LICENSE", "accept")
                    .withEnv("MQ_QMGR_NAME", "QM2")
                    .withEnv("MQ_APP_USER", "app")
                    .withEnv("MQ_APP_PASSWORD", TestInfrastructure.MQ_APP_PASSWORD)
                    .withEnv("MQ_ADMIN_PASSWORD", "omb-admin")
                    .withExposedPorts(1414)
                    .waitingFor(Wait.forLogMessage(".*Started web server.*", 1)
                            .withStartupTimeout(Duration.ofMinutes(3)));

    /** IBM MQ queues on QM2 used by the tests of named connections. */
    public static final List<String> QM2_QUEUES = List.of("DEV.OMB.NC.OUT", "DEV.OMB.NC.POISON", "DEV.OMB.NC.DLQ",
            "DEV.OMB.NC.RELOAD");

    static {
        RABBITMQ_2.start();
        IBM_MQ_2.start();
        TestInfrastructure.defineMqQueues(IBM_MQ_2, "QM2", QM2_QUEUES);
    }

    private SecondBrokers() {
    }

    /** A client for QM2 and the second RabbitMQ broker. */
    public static BrokerClient client() {
        return new BrokerClient("QM2", IBM_MQ_2, RABBITMQ_2);
    }

    public static String qm2ConnName() {
        return IBM_MQ_2.getHost() + "(" + IBM_MQ_2.getMappedPort(1414) + ")";
    }
}
