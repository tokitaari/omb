# Open Message Bridge (OMB)

Open Message Bridge moves messages between SMB (Samba / Windows) file shares, IBM MQ, RabbitMQ and
Azure Service Bus. You can configure filters and transformers for each route. The bridge uses
Java 21, Apache Camel and Spring Boot.

Main properties:

- Guaranteed delivery (at least one time) and the same order as at the source, for each route.
- Duplicate detection with PostgreSQL.
- Dead-letter endpoints, with resend and delete in the web UI.
- Configuration in files (GitOps) or in the database, with versions and an editor in the web UI.
- Login with OIDC or local users, with the roles viewer, operator and admin.
- Installation on Kubernetes (Helm chart, Argo CD, Ansible).
- Installation on Red Hat Enterprise Linux 8, 9 and 10 or Ubuntu 26.04 LTS (Podman and systemd).

## Architecture

The bridge reads messages from a source and writes them to a target. Each route has one source and
one target. PostgreSQL keeps the ids of delivered messages, the configuration versions and the
audit log.

```mermaid
flowchart LR
    subgraph sys["Message systems"]
        smb["SMB shares<br/>(Samba, Windows)"]
        mq["IBM MQ"]
        rmq["RabbitMQ"]
        sb["Azure Service Bus"]
    end
    subgraph omb["Open Message Bridge"]
        routes["Routes<br/>source → filter → transform → target"]
        dlq["Dead-letter handling<br/>resend, delete"]
        ui["Web UI and API<br/>port 8080"]
        mgmt["Health and metrics<br/>port 8081"]
    end
    pg[("PostgreSQL<br/>message ids, configuration,<br/>audit log")]
    idp["OIDC provider<br/>or local users"]
    prom["Prometheus"]
    users["Operators and admins,<br/>scripts"]
    smb & mq & rmq & sb <--> routes
    routes --> dlq
    routes --- pg
    ui --- pg
    users --> ui
    ui -. "login, tokens" .-> idp
    prom --> mgmt
```

The web UI shows the state of the connections and routes:

![Overview of the web UI with connections and routes](docs/images/ui-overview.png)

## Guides

| Guide | For | Content |
|---|---|---|
| [Installation guide](docs/installation-guide.md) | The person who installs the bridge | Kubernetes with the installer, Helm, Argo CD or Ansible; built-in PostgreSQL; RHEL, Rocky Linux and AlmaLinux 8, 9 and 10 and Ubuntu 26.04 with the installer or Ansible; a local test of a released image; verification of signatures |
| [Administration guide](docs/administration-guide.md) | Admins and operators | Procedures: add routes and connections, TLS, passwords, users and roles, dead letters, branding, monitoring, update, backup |
| [Configuration reference](docs/configuration-reference.md) | Admins | All configuration keys and Helm values |
| [Development guide](docs/start-dev.md) | Developers | Local build, test and run, with test messages and troubleshooting |
| [Releasing](docs/releasing.md) | Maintainers | Versions and the release process |
| [Ansible collection](deploy/ansible/README.md) | Ansible users | The roles `omb_rhel` and `omb_kubernetes` and their variables |
| [Test catalog](docs/testing/test-catalog.md) | Reviewers | Each test and what it proves |
| [ADR 0001](docs/adr/0001-technology-stack.md), [ADR 0002](docs/adr/0002-duplicate-detection-and-mq-format.md) | Everyone | The decisions about the technology stack, duplicate detection and the IBM MQ message format |

The changes of each version are in [CHANGELOG.md](CHANGELOG.md). The releases are on
[GitHub releases](https://github.com/tokitaari/omb/releases).

## Prerequisites

For local development:

- Java 21, Maven 3.9+
- Docker with Compose

## Quick start

WARNING: These steps are for local development only. Do not use the dev users and passwords on
other systems.

The [development guide](docs/start-dev.md) gives these steps with more data: test messages, the
Service Bus emulator and troubleshooting.

1. Run all tests (Docker must run).
2. Start PostgreSQL, RabbitMQ, IBM MQ, Samba and Keycloak.
3. Wait until `docker compose ps` shows each service as "healthy" or "running".
4. Start the bridge.

```sh
mvn verify
docker compose --profile keycloak up -d
docker compose ps
java -jar target/omb-*.jar --spring.config.additional-location=\
file:config/example-routes.yml,file:config/dev-local.yml,file:config/dev-oidc.yml
```

5. Open http://localhost:8080 and log in:

| Login | Users (password `<name>-pass`) | Configured in |
|---|---|---|
| Local form | `ada` (admin), `otto` (operator), `vera` (viewer) | [config/dev-local.yml](config/dev-local.yml) |
| "Log in with Keycloak" | `kim` (admin), `kate` (operator), `vic` (viewer), `nora` (no bridge role, refused) | [dev/keycloak/omb-realm.json](dev/keycloak/omb-realm.json), [config/dev-oidc.yml](config/dev-oidc.yml) |

6. To try a route, publish a message to `omb.in` in the RabbitMQ management UI
   (http://localhost:15672, `omb` / `omb-secret`). Then look at `DEV.QUEUE.2` in the IBM MQ web
   console (https://localhost:9443/ibmmq/console, `admin` / `omb-admin`). RabbitMQ makes the
   queues of the example routes when it starts (`dev/rabbitmq/definitions.json`).

Variants:

- Without Keycloak: start `docker compose up -d` and remove `file:config/dev-oidc.yml` from the
  start command. The bridge reads the provider configuration when it starts. If Keycloak does not
  run, the bridge does not start.
- With the Azure Service Bus emulator: add `--profile servicebus` (refer to the
  [development guide](docs/start-dev.md#7-azure-service-bus-emulator-optional)).

## Tests

```sh
mvn verify
```

The integration tests (`*IT`) start the same container images with Testcontainers. Thus Docker
must run. They do not need `docker compose`. The [test catalog](docs/testing/test-catalog.md)
tells what each test proves.

## License

Open Message Bridge has the [Apache License 2.0](LICENSE). Also refer to [NOTICE](NOTICE).

The image `ghcr.io/tokitaari/omb` has both files in `/licenses/` and the label
`org.opencontainers.image.licenses=Apache-2.0`. The image also contains third-party software
under its own licenses:

- The Java runtime (Eclipse Temurin, notices in `/opt/java/legal`).
- The distroless Debian base (license files in `/usr/share/doc`).
- The libraries in `/app/BOOT-INF/lib` (listed in the SBOM of each release).
