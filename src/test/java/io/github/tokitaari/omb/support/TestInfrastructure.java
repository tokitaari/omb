package io.github.tokitaari.omb.support;

import java.time.Duration;
import java.util.List;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.rabbitmq.RabbitMQContainer;
import org.testcontainers.utility.DockerImageName;

/**
 * Starts the same broker and share images as docker-compose.yml one time for each JVM,
 * and gives their coordinates as Spring properties.
 */
public final class TestInfrastructure {

    public static final String SMB_SHARE = "Shared";
    public static final String SMB_USER = "omb";
    public static final String SMB_PASSWORD = "omb-secret";
    public static final String MQ_APP_PASSWORD = "omb-secret";

    public static final RabbitMQContainer RABBITMQ =
            new RabbitMQContainer(DockerImageName.parse("rabbitmq:4.4.1-management"));

    @SuppressWarnings("resource")
    public static final GenericContainer<?> IBM_MQ =
            new GenericContainer<>(DockerImageName.parse("icr.io/ibm-messaging/mq:10.0.1.0-r2"))
                    .withEnv("LICENSE", "accept")
                    .withEnv("MQ_QMGR_NAME", "QM1")
                    .withEnv("MQ_APP_USER", "app")
                    .withEnv("MQ_APP_PASSWORD", MQ_APP_PASSWORD)
                    .withEnv("MQ_ADMIN_PASSWORD", "omb-admin")
                    .withExposedPorts(1414)
                    .waitingFor(Wait.forLogMessage(".*Started web server.*", 1)
                            .withStartupTimeout(Duration.ofMinutes(3)));

    @SuppressWarnings("resource")
    public static final GenericContainer<?> SAMBA =
            new GenericContainer<>(DockerImageName.parse("dockurr/samba:4.23.10"))
                    .withEnv("NAME", SMB_SHARE)
                    .withEnv("USER", SMB_USER)
                    .withEnv("PASS", SMB_PASSWORD)
                    .withExposedPorts(445)
                    .waitingFor(Wait.forListeningPort().withStartupTimeout(Duration.ofMinutes(1)));

    /** IBM MQ queues used by the bridge tests; the developer image authorises the app user for DEV.**. */
    public static final List<String> MQ_TEST_QUEUES = List.of(
            "DEV.OMB.IN", "DEV.OMB.OUT", "DEV.OMB.LATE", "DEV.OMB.POISON", "DEV.OMB.DLQ",
            "DEV.OMB.MQSTR", "DEV.OMB.JMS", "DEV.OMB.DEDUP", "DEV.OMB.OBS", "DEV.OMB.DLQINFO", "DEV.OMB.RS.IN", "DEV.OMB.RS.DLQ",
            "DEV.OMB.RT.DLQ", "DEV.OMB.NC.IN", "DEV.OMB.SH.A", "DEV.OMB.SH.B", "DEV.OMB.SH.DLQ",
            "DEV.OMB.HI.IN", "DEV.OMB.HI.OUT");

    public static final PostgreSQLContainer POSTGRES =
            new PostgreSQLContainer(DockerImageName.parse("postgres:18.7"))
                    // Spring keeps the contexts of the test classes, each with 10 connections. The default is 100.
                    .withCommand("postgres", "-c", "fsync=off", "-c", "max_connections=300")
                    .withDatabaseName("omb")
                    .withUsername("omb")
                    .withPassword("omb-secret");

    static {
        POSTGRES.start();
        RABBITMQ.start();
        IBM_MQ.start();
        SAMBA.start();
        defineMqQueues();
    }

    private static void defineMqQueues() {
        defineMqQueues(IBM_MQ, "QM1", MQ_TEST_QUEUES);
    }

    /** Defines local queues on a queue manager of the IBM MQ developer image. */
    public static void defineMqQueues(GenericContainer<?> container, String queueManager, List<String> queues) {
        StringBuilder mqsc = new StringBuilder();
        queues.forEach(q -> mqsc.append("DEFINE QLOCAL(").append(q).append(") REPLACE\n"));
        try {
            var result = container.execInContainer("bash", "-c", "printf '" + mqsc + "' | runmqsc " + queueManager);
            if (result.getExitCode() != 0) {
                throw new IllegalStateException("runmqsc failed: " + result.getStdout() + result.getStderr());
            }
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    /** Runs MQSC commands on the test queue manager QM1, for example to define a queue with special settings. */
    public static void runMqsc(String commands) {
        try {
            var result = IBM_MQ.execInContainer("bash", "-c", "printf '" + commands + "\\n' | runmqsc QM1");
            if (result.getExitCode() != 0) {
                throw new IllegalStateException("runmqsc failed: " + result.getStdout() + result.getStderr());
            }
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private TestInfrastructure() {
    }

    public static void register(DynamicPropertyRegistry registry) {
        registerDatabaseAndSmb(registry);

        registry.add("spring.rabbitmq.host", RABBITMQ::getHost);
        registry.add("spring.rabbitmq.port", RABBITMQ::getAmqpPort);
        registry.add("spring.rabbitmq.username", RABBITMQ::getAdminUsername);
        registry.add("spring.rabbitmq.password", RABBITMQ::getAdminPassword);

        registry.add("omb.ibmmq.queue-manager", () -> "QM1");
        registry.add("omb.ibmmq.channel", () -> "DEV.APP.SVRCONN");
        registry.add("omb.ibmmq.conn-name",
                () -> IBM_MQ.getHost() + "(" + IBM_MQ.getMappedPort(1414) + ")");
        registry.add("omb.ibmmq.user", () -> "app");
        registry.add("omb.ibmmq.password", () -> MQ_APP_PASSWORD);
    }

    /** Only PostgreSQL and the SMB connection {@code test}, for a bridge without RabbitMQ and IBM MQ. */
    public static void registerDatabaseAndSmb(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);

        registry.add("omb.smb.test.host", SAMBA::getHost);
        registry.add("omb.smb.test.port", () -> SAMBA.getMappedPort(445));
        registry.add("omb.smb.test.share", () -> SMB_SHARE);
        registry.add("omb.smb.test.username", () -> SMB_USER);
        registry.add("omb.smb.test.password", () -> SMB_PASSWORD);
    }

    public static String smbUri(String directory) {
        return "smb:" + SAMBA.getHost() + ":" + SAMBA.getMappedPort(445) + "/" + SMB_SHARE + "/" + directory
                + "?username=" + SMB_USER + "&password=" + SMB_PASSWORD;
    }
}
