package io.github.tokitaari.omb.config;

/**
 * A named Azure Service Bus namespace, configured under {@code omb.servicebus.<name>}. Service Bus
 * endpoints refer to it with {@code connection}.
 *
 * <p>The configuration has exactly one way to sign in:
 * <ul>
 *   <li>{@code connection-string}: a shared access signature (SAS) connection string. Give it with an
 *       environment variable or a Kubernetes Secret, not in plain configuration.</li>
 *   <li>{@code namespace}: the fully qualified namespace (for example {@code contoso.servicebus.windows.net}).
 *       The bridge signs in with Microsoft Entra ID through the Azure default credential chain.
 *       This chain uses workload identity in Kubernetes, managed identity, or
 *       {@code AZURE_CLIENT_ID} / {@code AZURE_TENANT_ID} / {@code AZURE_CLIENT_SECRET}.</li>
 * </ul>
 *
 * @param connectionString SAS connection string
 * @param namespace        fully qualified namespace for Entra ID sign-in
 */
public record ServiceBusConnection(String connectionString, String namespace) {

    public ServiceBusConnection {
        boolean sas = !EndpointDefinition.isBlank(connectionString);
        boolean entraId = !EndpointDefinition.isBlank(namespace);
        if (sas == entraId) {
            throw new IllegalArgumentException(
                    "servicebus connection requires either a connection-string (SAS) or a namespace (Entra ID), not both");
        }
        if (entraId && !namespace.matches("[A-Za-z0-9.-]+")) {
            throw new IllegalArgumentException("servicebus namespace must be a host name such as contoso.servicebus.windows.net");
        }
    }

    /** Whether the bridge signs in with Microsoft Entra ID rather than a connection string. */
    public boolean usesEntraId() {
        return !EndpointDefinition.isBlank(namespace);
    }

    @Override
    public String toString() {
        // Never print the connection string: it contains the access key.
        return usesEntraId() ? "ServiceBusConnection[" + namespace + ", Entra ID]" : "ServiceBusConnection[SAS]";
    }
}
