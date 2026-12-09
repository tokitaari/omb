# Open Message Bridge (OMB)

Bridges messages between SMB (Samba) file shares, IBM MQ and RabbitMQ, with
configurable filters and transformers. Built with Java 21, Apache Camel and
Spring Boot. See [ADR 0001](docs/adr/0001-technology-stack.md) for the stack decision.

## Prerequisites

- Java 21, Maven 3.9+
- Docker with Compose

## Local development

Start the local infrastructure:

```sh
docker compose up -d
docker compose ps   # wait until all services are "healthy"
```

| Service | Address | Credentials |
|---|---|---|
| RabbitMQ AMQP | `localhost:5672` | `omb` / `omb-secret` |
| RabbitMQ management UI | http://localhost:15672 | `omb` / `omb-secret` |
| IBM MQ listener | `localhost(1414)`, QM `QM1`, channel `DEV.APP.SVRCONN` | `app` / `omb-secret` |
| IBM MQ web console | https://localhost:9443/ibmmq/console | `admin` / `omb-admin` |
| SMB share | `//localhost:1445/Shared` | `omb` / `omb-secret` |

These credentials are for local development only.

Run the application against it:

```sh
mvn package -DskipITs
java -jar target/omb-0.1.0-SNAPSHOT.jar
curl http://localhost:8080/actuator/health
```

## Tests

```sh
mvn verify
```

See [docs/testing/test-catalog.md](docs/testing/test-catalog.md) for what each test proves.

Integration tests (`*IT`) start the same container images with Testcontainers, so
Docker must be running. They do not need `docker compose`.
