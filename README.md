# Open Message Bridge (OMB)

Bridges messages between SMB (Samba / Windows) file shares, IBM MQ and RabbitMQ, with
configurable filters and transformers. Built with Java 21, Apache Camel and
Spring Boot. See [ADR 0001](docs/adr/0001-technology-stack.md) for the stack decision and [ADR 0002](docs/adr/0002-duplicate-detection-and-mq-format.md) for duplicate detection and the IBM MQ message format.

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
| PostgreSQL (duplicate detection) | `localhost:5432`, database `omb` | `omb` / `omb-secret` |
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
| `type: smb` | `connection` (name under `omb.smb`) and `directory`; see below |
| `target.message-format` | IBM MQ only: `mqstr` (default, plain string without RFH2 header, readable by any MQ application) or `jms` (JMS message with RFH2 header) |
| `filter` | Optional [Camel Simple](https://camel.apache.org/components/latest/languages/simple-language.html) predicate; non-matching messages are consumed and dropped |
| `transform` | Optional Camel Simple expression for the new body |
| `redelivery` | `max-redeliveries` (default `-1` = forever), `initial-delay` (1s), `max-delay` (1m), exponential back-off |
| `dead-letter` | Endpoint for messages that still fail after the last retry; required when `max-redeliveries` is finite |

Write Camel expressions as `$simple{...}` (for example `$simple{body}`, `$simple{date:now:yyyyMMdd}`).
Spring resolves `${...}` in configuration itself and would change expressions such as `${date:now:yyyy}`.

Delivery is at-least-once and ordered per route: a source message is only acknowledged after the
target confirmed it (RabbitMQ publisher confirms with `mandatory`, IBM MQ transacted sessions) or
it was moved to the dead-letter endpoint. RabbitMQ queues and exchanges are not created by the bridge.

### Dead letters

A message is moved to the `dead-letter` endpoint, unchanged as it arrived, once the last retry
failed; the route then continues with the next message. Nothing processes dead letters
automatically. Each dead letter carries these headers (RabbitMQ message headers, IBM MQ message
properties):

| Header | Content |
|---|---|
| `ombDeadLetterRoute` | Route id |
| `ombDeadLetterSource` | Where the message came from, e.g. `ibmmq:DEV.QUEUE.1`, `rabbitmq:orders`, `smb:nas:outbox` |
| `ombDeadLetterReason` | Exception class and message of the last failure (at most 1000 characters) |
| `ombDeadLetterFailedAt` | Time of parking, ISO-8601 UTC |
| `ombDeadLetterAttempts` | Number of delivery attempts made |

IBM MQ dead letters are always written in JMS format (with RFH2 header), whatever `message-format`
says, because IBM MQ drops message properties from plain MQSTR messages. An SMB dead-letter
directory cannot carry headers; the details are then only in the log.

Every dead letter increments the Prometheus counter `omb_dead_letters_total{route="..."}`, which
exists with value 0 from start-up for every route with a dead-letter endpoint.

### SMB shares

Shares are defined once under `omb.smb.<name>` (`host`, `port` default 445, `share`, `username`,
`password`, optional `domain`) and referenced by endpoints with `connection: <name>`. Pass the
password via an environment variable, e.g. `password: ${OMB_SMB_PASSWORD}`.

- **As source**, every file in `directory` becomes one message (body = file content), oldest first.
  A file is only read once it has not changed for 1 second. Hidden files (name starting with `.`)
  are ignored, so uploaders should write to a hidden or temporary name and rename when done; a
  sender that pauses longer than 1 second mid-upload could otherwise be read early. Delivered files
  are moved to `directory/.done` (`after-read: move`, default) or deleted (`after-read: delete`).
- **As target**, every message becomes one file in `directory`. The name comes from `file-name`
  (Camel Simple expression), otherwise the source file name, otherwise `<timestamp>-<id>.msg`.
  Files are written under a hidden temporary name and renamed when complete; an existing file with
  the same name is replaced. Names containing `: * ? " < > | \` or control characters are rejected
  (the message is retried or parked in the dead-letter endpoint), because SMB would otherwise store
  the content in an alternate data stream that normal readers do not see.

Duplicates are filtered by source message id (IBM MQ `MsgId`, RabbitMQ `message_id`, for files
name + modification time + size). Processed
ids are stored in PostgreSQL (table `CAMEL_MESSAGEPROCESSED`, created at start-up) and deleted after
`omb.idempotency.retention` (default `7d`). Messages without an id are never treated as duplicates.

| Setting | Default |
|---|---|
| `OMB_DB_URL` | `jdbc:postgresql://localhost:5432/omb` |
| `OMB_DB_USER` / `OMB_DB_PASSWORD` | `omb` / `omb-secret` |
| `omb.idempotency.retention` | `7d` |
| `omb.idempotency.cleanup-interval` | `1h` |

## Kubernetes

Build the image and install the Helm chart:

```sh
mvn package -DskipTests
docker build -t <registry>/omb:0.1.0-SNAPSHOT .
docker push <registry>/omb:0.1.0-SNAPSHOT

kubectl create secret generic omb-credentials \
  --from-literal=RABBITMQ_PASSWORD=... --from-literal=IBMMQ_PASSWORD=... --from-literal=OMB_DB_PASSWORD=...
helm install omb deploy/helm/omb \
  --set image.repository=<registry>/omb --set secrets.existingSecret=omb-credentials \
  -f my-values.yaml
```

- Bridge routes and SMB connections go into `config` in the values (see `e2e/values-e2e.yaml`).
  Passwords stay in the Secret: list extra keys under `secrets.extraEnv` and reference them as
  `${KEY}` in `config`.
- Exactly one replica with the `Recreate` strategy: each route has a single consumer to keep order,
  so the chart refuses `replicaCount` other than 1.
- Probes: liveness `/actuator/health/liveness` (does not depend on brokers), readiness
  `/actuator/health/readiness` (RabbitMQ, IBM MQ and database must be reachable).
- Metrics: `/actuator/prometheus` (per-route counters such as `camel_exchanges_succeeded_total`);
  the Service has Prometheus scrape annotations, `metrics.serviceMonitor.enabled=true` adds a ServiceMonitor.
- Alerting: `metrics.prometheusRule.enabled=true` adds a PrometheusRule with alert `OmbDeadLetters`
  (severity `warning`), which fires for a route as soon as a message was dead-lettered within
  `metrics.prometheusRule.window` (default `15m`).
- The PostgreSQL database for duplicate detection is provided by the operator.

Chart tests: `python3 -m unittest discover -s deploy/helm/omb/tests`.
End-to-end test in a local [kind](https://kind.sigs.k8s.io/) cluster: `e2e/kind-e2e.sh`.

## Tests

```sh
mvn verify
```

See [docs/testing/test-catalog.md](docs/testing/test-catalog.md) for what each test proves.

Integration tests (`*IT`) start the same container images with Testcontainers, so
Docker must be running. They do not need `docker compose`.
