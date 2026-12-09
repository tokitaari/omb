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

## Configuring bridge routes

Routes are defined under `omb.routes` in any Spring Boot configuration source. See
[config/example-routes.yml](config/example-routes.yml):

```sh
java -jar target/omb-0.1.0-SNAPSHOT.jar --spring.config.additional-location=file:config/example-routes.yml
```

| Key | Meaning |
|---|---|
| `id` | Unique route id |
| `source`, `target` | `type: ibmmq` with `queue`, or `type: rabbitmq` with `queue` (or, as target, `exchange` + `routing-key`) |
| `filter` | Optional [Camel Simple](https://camel.apache.org/components/latest/languages/simple-language.html) predicate; non-matching messages are consumed and dropped |
| `transform` | Optional Camel Simple expression for the new body |
| `redelivery` | `max-redeliveries` (default `-1` = forever), `initial-delay` (1s), `max-delay` (1m), exponential back-off |
| `dead-letter` | Endpoint for messages that still fail after the last retry; required when `max-redeliveries` is finite |

Delivery is at-least-once and ordered per route: a source message is only acknowledged after the
target confirmed it (RabbitMQ publisher confirms with `mandatory`, IBM MQ transacted sessions) or
it was moved to the dead-letter endpoint. RabbitMQ queues and exchanges are not created by the bridge.

## Tests

```sh
mvn verify
```

See [docs/testing/test-catalog.md](docs/testing/test-catalog.md) for what each test proves.

Integration tests (`*IT`) start the same container images with Testcontainers, so
Docker must be running. They do not need `docker compose`.
