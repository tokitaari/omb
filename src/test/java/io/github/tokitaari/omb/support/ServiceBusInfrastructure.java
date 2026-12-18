package io.github.tokitaari.omb.support;

import java.time.Duration;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.azure.ServiceBusEmulatorContainer;
import org.testcontainers.containers.Network;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.mssqlserver.MSSQLServerContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

/**
 * Starts the official Azure Service Bus emulator one time for each JVM, only for the tests that
 * need it. The emulator stores its state in a SQL Server, which also starts. Queues, topics and
 * subscriptions come from {@code src/test/resources/servicebus/emulator-config.json}. The emulator
 * cannot create them at runtime.
 */
public final class ServiceBusInfrastructure {

    private static final Network NETWORK = Network.newNetwork();

    @SuppressWarnings("resource")
    public static final MSSQLServerContainer SQL_SERVER =
            new MSSQLServerContainer(DockerImageName.parse("mcr.microsoft.com/mssql/server:2022-latest"))
                    .acceptLicense()
                    .withPassword("Omb-emulator-1")
                    .withNetwork(NETWORK)
                    .withNetworkAliases("sqlserver");

    @SuppressWarnings("resource")
    public static final ServiceBusEmulatorContainer EMULATOR =
            new ServiceBusEmulatorContainer(DockerImageName.parse("mcr.microsoft.com/azure-messaging/servicebus-emulator:latest"))
                    .acceptLicense()
                    .withConfig(MountableFile.forClasspathResource("servicebus/emulator-config.json"))
                    .withNetwork(NETWORK)
                    .withMsSqlServerContainer(SQL_SERVER)
                    .waitingFor(Wait.forLogMessage(".*Emulator Service is Successfully Up!.*", 1)
                            .withStartupTimeout(Duration.ofMinutes(3)));

    static {
        SQL_SERVER.start();
        EMULATOR.start();
    }

    private ServiceBusInfrastructure() {
    }

    /** SAS connection string of the emulator namespace. */
    public static String connectionString() {
        return EMULATOR.getConnectionString();
    }

    /** Registers the emulator as Service Bus connection {@code test}. */
    public static void register(DynamicPropertyRegistry registry) {
        registry.add("OMB_SERVICEBUS_TEST_CONNECTION_STRING", ServiceBusInfrastructure::connectionString);
        registry.add("omb.servicebus.test.connection-string", () -> "${OMB_SERVICEBUS_TEST_CONNECTION_STRING}");
    }
}
