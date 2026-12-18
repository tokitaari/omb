# Open Message Bridge (OMB)

Bridges messages between SMB (Samba / Windows) file shares, IBM MQ and RabbitMQ, with
configurable filters and transformers. Built with Java 21, Apache Camel and
Spring Boot. See [ADR 0001](docs/adr/0001-technology-stack.md) for the stack decision and [ADR 0002](docs/adr/0002-duplicate-detection-and-mq-format.md) for duplicate detection and the IBM MQ message format.

## Prerequisites

- Java 21, Maven 3.9+
- Docker with Compose

## Quick start

Build, test and run the bridge locally with the dev users (local development only). The
step-by-step guide with test messages, the Service Bus emulator and troubleshooting is
[docs/start-dev.md](docs/start-dev.md).

Run all tests (Docker must be running), start PostgreSQL, RabbitMQ, IBM MQ, Samba and Keycloak,
wait until `docker compose ps` shows every service as "healthy" or "running", then start the
bridge:

```sh
mvn verify
docker compose --profile keycloak up -d
docker compose ps
java -jar target/omb-*.jar --spring.config.additional-location=\
file:config/example-routes.yml,file:config/dev-local.yml,file:config/dev-oidc.yml
```

Open http://localhost:8080 and log in:

| Login | Users (password `<name>-pass`) | Configured in |
|---|---|---|
| Local form | `ada` (admin), `otto` (operator), `vera` (viewer) | [config/dev-local.yml](config/dev-local.yml) |
| "Log in with Keycloak" | `kim` (admin), `kate` (operator), `vic` (viewer), `nora` (no bridge role, refused) | [dev/keycloak/omb-realm.json](dev/keycloak/omb-realm.json), [config/dev-oidc.yml](config/dev-oidc.yml) |

Without Keycloak, start `docker compose up -d` and leave out `file:config/dev-oidc.yml`: the
bridge reads the provider configuration at startup and does not start while Keycloak is down.
Add `--profile servicebus` for the Azure Service Bus emulator (see below). RabbitMQ creates the
queues of the example routes at startup (`dev/rabbitmq/definitions.json`); to try a route, publish
to `omb.in` in the RabbitMQ management UI and watch `DEV.QUEUE.2` in the IBM MQ web console.

## Local development

Start the local infrastructure and wait until `docker compose ps` shows every service as
"healthy":

```sh
docker compose up -d
docker compose ps
```

| Service | Address | Credentials |
|---|---|---|
| PostgreSQL (duplicate detection) | `localhost:5432`, database `omb` | `omb` / `omb-secret` |
| RabbitMQ AMQP | `localhost:5672` | `omb` / `omb-secret` |
| RabbitMQ management UI | http://localhost:15672 | `omb` / `omb-secret` |
| IBM MQ listener | `localhost(1414)`, QM `QM1`, channel `DEV.APP.SVRCONN` | `app` / `omb-secret` |
| IBM MQ web console | https://localhost:9443/ibmmq/console | `admin` / `omb-admin` |
| SMB share | `//localhost:1445/Shared` | `omb` / `omb-secret` |
| Keycloak (profile `keycloak`), realm `omb` | http://localhost:8180 | console `admin` / `admin`; realm users see Quick start |
| Azure Service Bus emulator (profile `servicebus`) | `localhost:5673`, queues `omb.in`, `omb.out`, `omb.sessions` (sessions), `omb.dlq`, `omb.dlq.events`, topic `omb.events` with subscription `omb` | connection string below |

These credentials are for local development only.

The Azure Service Bus emulator needs about 2 GB of memory and starts only on request:
`docker compose --profile servicebus up -d`. Its connection string is
`Endpoint=sb://localhost:5673;SharedAccessKeyName=RootManageSharedAccessKey;SharedAccessKey=SAS_KEY_VALUE;UseDevelopmentEmulator=true;`.

Run the application against it:

```sh
mvn package -DskipITs
java -jar target/omb-*.jar --spring.config.additional-location=file:config/dev-local.yml
curl http://localhost:8081/actuator/health
```

## Configuring bridge routes

Routes are defined under `omb.routes` in any Spring Boot configuration source. See
[config/example-routes.yml](config/example-routes.yml):

```sh
java -jar target/omb-*.jar \
  --spring.config.additional-location=file:config/example-routes.yml,file:config/dev-local.yml
```

| Key | Meaning |
|---|---|
| `id` | Unique route id |
| `source`, `target` | `type: ibmmq` with `queue`, or `type: rabbitmq` with `queue` (or, as target, `exchange` + `routing-key`); optional `connection` (named connection, see below) |
| `type: smb` | `connection` (name under `omb.smb`) and `directory`; see below |
| `type: servicebus` | `connection` (name under `omb.servicebus`) and `queue`, or `topic` (as source with `subscription`); optional `sessions: true`; see below |
| `target.message-format` | IBM MQ only: `mqstr` (default, plain string without RFH2 header, readable by any MQ application) or `jms` (JMS message with RFH2 header) |
| `filter` | Optional [Camel Simple](https://camel.apache.org/components/latest/languages/simple-language.html) predicate; non-matching messages are consumed and dropped |
| `transform` | Optional Camel Simple expression for the new body |
| `redelivery` | `max-redeliveries` (default `-1` = forever), `initial-delay` (1s), `max-delay` (1m), exponential back-off; `dead-letter-immediately-on`: own error classes that are parked at once (see *Message errors*) |
| `dead-letter` | Endpoint for messages that still fail after the last retry; required when `max-redeliveries` is finite |

Write Camel expressions as `$simple{...}` (for example `$simple{body}`, `$simple{date:now:yyyyMMdd}`).
Spring resolves `${...}` in configuration itself and would change expressions such as `${date:now:yyyy}`.

Expressions may only use message data: `body`, `header.<name>` (or `headers.<name>`,
`header[<name>]`), `date:now:...` / `date:header.<name>:...`, `messageId`, `exchangeId`, `routeId`,
`uuid`, `messageTimestamp`, and after the body or a header the string methods `substring`,
`toUpperCase`, `toLowerCase`, `trim`, `strip`, `replace`, `length`, `startsWith`, `endsWith`,
`contains`, `indexOf`, `isEmpty`, `isBlank`, `equals`, `equalsIgnoreCase` and `toString`. Everything
else, such as `${env:...}`, `${sys...}`, `${bean:...}`, `${exchange...}` or `getClass()`, is refused,
because it would let whoever edits routes read the secrets of the pod or run code. In file mode
`omb.config.unrestricted-expressions: true` lifts the limit (logged at start); database mode always
applies it.

Delivery is at-least-once and ordered per route: a source message is only acknowledged after the
target confirmed it (RabbitMQ publisher confirms with `mandatory`, IBM MQ transacted sessions,
Service Bus send acknowledgement) or it was moved to the dead-letter endpoint. RabbitMQ queues and exchanges are not created by the bridge.

### Dead letters

A message is moved to the `dead-letter` endpoint, unchanged as it arrived, once the last retry
failed; the route then continues with the next message. Nothing processes dead letters
automatically. Each dead letter carries these headers (RabbitMQ message headers, IBM MQ message
properties, Service Bus application properties):

| Header | Content |
|---|---|
| `ombDeadLetterRoute` | Route id |
| `ombDeadLetterSource` | Where the message came from, e.g. `ibmmq:DEV.QUEUE.1`, `rabbitmq:orders`, `smb:nas:outbox` |
| `ombDeadLetterReason` | Exception class and message of the last failure (at most 1000 characters) |
| `ombDeadLetterFailedAt` | Time of parking, ISO-8601 UTC |
| `ombDeadLetterAttempts` | Number of delivery attempts made |
| `ombDeadLetterKind` | `message-error` (parked after the first attempt, see *Message errors*) or `retries-exhausted` |

IBM MQ dead letters are always written in JMS format (with RFH2 header), whatever `message-format`
says, because IBM MQ drops message properties from plain MQSTR messages. An SMB dead-letter
directory cannot carry headers; the details are then only in the log.

Each dead letter also carries `ombDeadLetterId` (unique id) and, for messages that came from an SMB
share, `ombDeadLetterFileName`, for messages from a Service Bus session `ombDeadLetterSessionId`
(a resent message returns to that session).

A Service Bus dead-letter endpoint is a queue without sessions, e.g.
`dead-letter: {type: servicebus, connection: azure, queue: orders.dlq}`; the message is sent with
`ombDeadLetterId` as `MessageId`. To take one dead letter out of the queue, the bridge receives the
queue in order up to it and *defers* the messages it passes: they stay in the queue, are still
listed in order and are later taken by their sequence number. So every message is received at most
once for this, and resending or deleting never uses up the queue's max delivery count. Dead letters
of a route whose source is a Service Bus *topic* cannot be resent (the message would reach every
subscription), only deleted.

Dead letters stay in the dead-letter endpoint (queue or directory) until they are resent, deleted
or expire; the bridge keeps no copy of its own. They can be listed, downloaded, sent back to the
route's source ("resend") or deleted in the web UI.
A resent message is written to the end of the source queue or into the source directory under its
original file name and is then processed like a new message, so it comes after messages that
arrived in the meantime. It is removed from the dead-letter endpoint only after the source accepted
it.

Every dead letter increments the Prometheus counter `omb_dead_letters_total{route="..."}`, which
exists with value 0 from start-up for every route with a dead-letter endpoint.

Dead letters are kept until someone resends or deletes them, unless the dead-letter endpoint has a
`retention`, e.g. `dead-letter: {type: rabbitmq, queue: orders.dlq, retention: 30d}`. A job then
deletes dead letters parked longer ago, by default every hour (`omb.dead-letter-retention.interval`,
first run `omb.dead-letter-retention.initial-delay` after start, default `5m`). The parking time is
`ombDeadLetterFailedAt`, otherwise the time the endpoint records (IBM MQ put time, RabbitMQ
timestamp, SMB file time); dead letters without either are kept. Each run checks up to 1000 dead
letters per route; more follow in the next run. Deletions are written to the audit log (user
`system`, action `dead-letter.expire`) and counted in `omb_dead_letters_expired_total{route="..."}`;
the web UI shows when each dead letter expires.

#### Message errors

Some failures are caused by the message itself and would fail the same way on every retry. A route
with a dead-letter endpoint parks such a message after the first attempt, unchanged as it
arrived, and goes on with the next message, even when it retries other failures forever:

- the route's `filter` or `transform` fails for this message (for example a missing field);
- the body cannot be converted for the target (type conversion or character set);
- the target file name is one SMB refuses (empty, or `: * ? " < > | \` and control characters);
- the message is too large for the target: IBM MQ reasons 2030 and 2031 (`MAXMSGL` of the queue
  or queue manager), RabbitMQ `larger than configured max size`, Service Bus *message size exceeded*.

Failures of the surroundings, such as a broker that is down, a timeout, missing access or a
missing queue, are retried as configured: they hit every message and are fixed outside the bridge.
A route can add its own error classes (full names; subclasses and wrapped causes count too), for
example to park messages to a missing RabbitMQ queue at once:

```yaml
redelivery:
  max-redeliveries: 5
  dead-letter-immediately-on:
    - io.github.tokitaari.omb.bridge.ReliableRabbitSender$RabbitDeliveryException
```

An unknown class name is refused when the configuration is loaded. Such dead letters carry
`ombDeadLetterKind: message-error` and `ombDeadLetterAttempts: 1`, and the web UI marks them
*Message error, not retried*. A route without a dead-letter endpoint has nowhere to park the
message, so it keeps retrying it; the log then says once per message that the message itself
causes the failure and that a dead-letter endpoint would park it.

#### Sharing a dead-letter queue

Give each route its own dead-letter queue unless you have a reason not to: that is the simplest
setup, and a queue then shows at a glance which route has problems. Routes may still share one
queue per system, e.g. several routes with
`dead-letter: {type: ibmmq, queue: OMB.DLQ}`. Routes share a queue when their dead-letter
endpoints name the same system, connection and queue (Service Bus queue names ignore case; two
connection names that point to the same broker are not recognised as the same, so use the same
connection name).

In a shared queue each route only lists, resends, deletes and expires the dead letters whose
`ombDeadLetterRoute` names it, so its `retention` applies to its own dead letters only. The web UI
names the other routes sharing the queue. Messages that name none of these routes (put there by
hand, or parked by a route that was renamed or removed) are left in place and only counted on the
dead-letter page; remove them with the tools of the message broker. A route with a queue of its
own still sees every message in it, with or without `ombDeadLetterRoute`.

IBM MQ filters by route itself (message selector). RabbitMQ and Service Bus cannot, so the bridge
reads up to 10,000 messages of the queue for each page or action and keeps the route's own; in a
shared queue with more messages, the route's dead letters beyond them are not reached until earlier
ones are removed.

An SMB dead-letter directory cannot be shared, because a file carries no route: a configuration in
which two routes park dead letters in the same directory of the same SMB connection is refused.

### Several RabbitMQ brokers and IBM MQ queue managers

The broker in `spring.rabbitmq.*` and the queue manager in `omb.ibmmq.*` (environment variables
`RABBITMQ_*` and `IBMMQ_*`, Helm values `rabbitmq` and `ibmmq`) are the connection named
`default`; endpoints without `connection` use it, so existing configurations work unchanged.
Further brokers and queue managers are defined under `omb.rabbitmq.connections.<name>` and
`omb.ibmmq.connections.<name>` and referenced by endpoints (source, target and dead letter) with
`connection: <name>`:

```yaml
omb:
  rabbitmq:
    connections:
      partner:
        host: rmq.partner.local
        port: 5672              # default
        virtual-host: /         # default
        username: omb
        password: ${OMB_RABBITMQ_PARTNER_PASSWORD}
  ibmmq:
    connections:
      central:
        queue-manager: QM2
        channel: DEV.APP.SVRCONN
        conn-name: mq2(1414)
        user: app
        password: ${OMB_IBMMQ_CENTRAL_PASSWORD}
  routes:
    - id: central-to-partner
      source: {type: ibmmq, connection: central, queue: ORDERS.OUT}
      target: {type: rabbitmq, connection: partner, queue: orders}
      redelivery: {max-redeliveries: 5}
      dead-letter: {type: ibmmq, connection: central, queue: ORDERS.DLQ}
```

Names use letters, digits, `-` and `_`; `default` is reserved. Each named connection is set up
like the default one: IBM MQ with one cached connection and transacted sessions, RabbitMQ with
publisher confirms. Dead letters are listed, resent and deleted through the connection of the
dead-letter endpoint, and resending writes to the source through the source's connection.
`ombDeadLetterSource` and the web UI name the connection, e.g. `ibmmq:central:ORDERS.OUT`;
endpoints on the default connection are shown as before. Readiness checks the named connections
that routes use (health components `rabbitConnections` and `ibmmqConnections`), so the pod is not
ready while one of them is down.

#### Without a default RabbitMQ or IBM MQ connection

A bridge that only connects SMB shares or Service Bus, or only uses named connections, needs no
default broker. Switch the default connections off with `omb.rabbitmq.enabled: false` and
`omb.ibmmq.enabled: false` (environment variables `OMB_RABBITMQ_ENABLED`, `OMB_IBMMQ_ENABLED`;
Helm values `rabbitmq.enabled`, `ibmmq.enabled`; all `true` by default). A switched-off default
connection is never opened, readiness no longer checks it (health components `rabbit` and `jms`
disappear), and the editor lists it as *switched off*. Endpoints that would use it are refused: at
start-up for configuration files, and when validating or applying in the editor or the API, for
example `omb.routes[1].source: uses the default RabbitMQ connection, which is switched off
(omb.rabbitmq.enabled=false); name a connection under omb.rabbitmq.connections`. The connection
test reports the same for such an endpoint.

### TLS for RabbitMQ and IBM MQ

Every RabbitMQ and IBM MQ connection can use TLS: a named connection with a `tls` block, the
default connections with `omb.rabbitmq.tls` and `omb.ibmmq.tls` (Helm values `rabbitmq.tls` and
`ibmmq.tls`). Without it a connection stays unencrypted as before.

```yaml
omb:
  rabbitmq:
    connections:
      partner:
        host: rmq.partner.local
        port: 5671
        username: omb
        password: ${OMB_RABBITMQ_PARTNER_PASSWORD}
        tls:
          ca: /etc/omb/tls/partner/ca.crt
          certificate: /etc/omb/tls/partner/tls.crt
          private-key: /etc/omb/tls/partner/tls.key
  ibmmq:
    connections:
      central:
        queue-manager: QM2
        channel: OMB.TLS.SVRCONN
        conn-name: mq2(1414)
        tls:
          truststore: /etc/omb/tls/central/truststore.p12
          truststore-password: ${OMB_TLS_CENTRAL_TRUSTSTORE_PASSWORD}
          cipher-suite: TLS_AES_256_GCM_SHA384
          peer-name: CN=qm2.example.com
```

| Setting | Meaning |
|---|---|
| `ca` | PEM file with the certificate authority to trust (required, or `truststore`) |
| `truststore`, `truststore-password` | the same as PKCS12 file |
| `certificate`, `private-key` | PEM files of the client certificate: mutual TLS (optional) |
| `private-key-password` | password of an encrypted private key |
| `keystore`, `keystore-password` | client certificate and key as PKCS12 file, instead of `certificate` and `private-key` |
| `verify-hostname` | check that the host name matches the server certificate (default `true`) |
| `cipher-suite` | IBM MQ only, required: the cipher suite matching the channel's CipherSpec, as Java name, e.g. `TLS_AES_256_GCM_SHA384` for a channel with CipherSpec `TLS_AES_256_GCM_SHA384`, `ANY_TLS13` or `ANY_TLS12_OR_HIGHER` |
| `peer-name` | IBM MQ only: the distinguished name the queue manager's certificate must match (`SSLPEERNAME`) |
| `enabled` | `false` switches TLS off without removing the settings (default `true`) |

Mount the files from a Kubernetes Secret (Helm value `tls.secrets`, see *Kubernetes*); a Secret of
type `kubernetes.io/tls`, e.g. from cert-manager, has `ca.crt`, `tls.crt` and `tls.key`. Passwords
are `${VAR}` references to the Secret like the connection passwords; in database mode plain
passwords are refused and the files must exist. The bridge uses TLS 1.2 or 1.3 and the standard
Java cipher suite names for IBM MQ (`com.ibm.mq.cfg.useIBMCipherMappings=false`).

Connections load their certificates when they open. After a certificate was renewed, restart the
bridge (or apply a changed configuration in database mode). The gauge
`omb_tls_certificate_expiry_seconds` (labels `system`, `connection`, `certificate` = `ca` or
`client`) shows the seconds until the earliest loaded certificate of each TLS connection expires,
negative once expired; the alert `OmbTlsCertificateExpiresSoon` of the chart fires 14 days before.

### SMB shares

Shares are defined once under `omb.smb.<name>` (`host`, `port` default 445, `share`, `username`,
`password`, optional `domain`) and referenced by endpoints with `connection: <name>`. Pass the
password via an environment variable, e.g. `password: ${OMB_SMB_PASSWORD}`.

- **As source**, every file in `directory` becomes one message (body = file content), oldest first.
  A file is only read once it has not changed for `stable-for` (default `1s`, e.g. `stable-for: 30s`
  for slow or pausing writers). Hidden files (name starting with `.`) are ignored, so uploaders
  should write to a hidden or temporary name and rename when done; a sender that pauses longer
  than `stable-for` mid-upload could otherwise be read early. A longer `stable-for` delays every
  file by that time. Delivered files
  are moved to `directory/.done/<yyyy-MM-dd>` (`after-read: move`, default) or deleted
  (`after-read: delete`). The date is the day of the move in the time zone of the bridge. Each day
  has its own folder, because Samba moves a file into a folder with many files slowly (in the
  load test, 71 ms for each file with 26,800 files in the folder, 2 ms with an empty folder).
  To delete moved files after a time, set `done-retention` on the source, e.g.
  `source: {type: smb, connection: nas, directory: outbox, done-retention: 30d}` (minimum `1d`).
  A job then deletes each day folder when its day is older than the retention, by default every
  hour (`omb.done-retention.interval`, first run `omb.done-retention.initial-delay` after start,
  default `5m`). It also deletes files directly in `.done` (moved by a bridge before 0.3.7) when
  their last change is older than the retention. It does not delete other folders in `.done`.
  Each deletion is written to the audit log and counted in `omb_done_files_expired_total`. Without
  `done-retention`, the bridge keeps all moved files.
- **As target**, every message becomes one file in `directory`. The name comes from `file-name`
  (Camel Simple expression), otherwise the source file name, otherwise `<timestamp>-<id>.msg`.
  Files are written under a hidden temporary name and renamed when complete; an existing file with
  the same name is replaced. Names containing `: * ? " < > | \` or control characters are rejected,
  because SMB would otherwise store the content in an alternate data stream that normal readers do
  not see. `/` creates subdirectories, but a name must stay inside `directory`: names starting with
  `/`, with an empty, `.` or `..` part, starting with `.omb-tmp-` or naming a Windows device (`CON`,
  `NUL`, `COM1`, ...) are rejected too. A rejected name is a message error: the message goes straight
  to the dead-letter endpoint.

### Azure Service Bus

Namespaces are defined once under `omb.servicebus.<name>` and referenced by endpoints with
`connection: <name>`. Each connection signs in one of two ways:

- `connection-string`: a shared access signature (SAS) connection string, passed via an
  environment variable, e.g. `connection-string: ${OMB_SERVICEBUS_AZURE_CONNECTION_STRING}`.
- `namespace`: the fully qualified namespace, e.g. `contoso.servicebus.windows.net`. The bridge
  signs in with Microsoft Entra ID through the Azure default credential chain: workload identity in
  Kubernetes (see below), a managed identity, or `AZURE_CLIENT_ID` / `AZURE_TENANT_ID` /
  `AZURE_CLIENT_SECRET`. The identity needs the roles *Azure Service Bus Data Receiver* (sources)
  and *Azure Service Bus Data Sender* (targets).

```yaml
omb:
  servicebus:
    azure:
      namespace: contoso.servicebus.windows.net
  routes:
    - id: orders-to-azure
      source: {type: ibmmq, queue: DEV.QUEUE.1}
      target: {type: servicebus, connection: azure, queue: orders}
    - id: events-from-azure
      source: {type: servicebus, connection: azure, topic: events, subscription: omb}
      target: {type: rabbitmq, queue: events}
```

- **As source**, messages are received with peek-lock, one at a time and without prefetch, so order
  is kept. A message is completed only after the target accepted it (or it was parked as dead
  letter) and abandoned when that failed, so Service Bus delivers it again. The lock is renewed
  while the route retries. With `sessions: true` (for queues and subscriptions that require
  sessions) up to 8 sessions are processed in parallel, each in order. Service Bus moves a message to
  its own dead-letter queue after the entity's *max delivery count*; with the bridge's retries this
  only happens when the bridge's dead-letter endpoint fails too.
- **Strict order needs sessions.** When a route stops, the bridge gives back a message that it
  received during the stop, so Service Bus can deliver it again at once. But after a crash of the
  bridge or a network failure, a received message stays locked until its lock expires (60 s by
  default). Without sessions, Service Bus gives the newer messages first in this time, so they pass
  the locked message. With sessions, Service Bus gives no message of a locked session to another
  receiver. If the order of the messages is important, use queues or subscriptions that require
  sessions and set `sessions: true`.
- **As target**, a message is sent to the queue or topic and the route waits for Service Bus to
  accept it. The `MessageId` is the message's id at its source (IBM MQ `MsgId`, RabbitMQ
  `message_id`, Service Bus `MessageId`, for files name + modification time + size), also in the
  application property `omb-source-message-id`. With *duplicate detection* enabled on the queue or
  topic, Service Bus drops a message the bridge sends a second time, e.g. after a crash. With
  `sessions: true` a message keeps its Service Bus session id, otherwise the route id is the session.
- Text bodies are sent as `text/plain`, others as `application/octet-stream`.
- Queues, topics and subscriptions are not created by the bridge. As dead-letter endpoint, see
  [Dead letters](#dead-letters).

Duplicates are filtered by source message id (IBM MQ `MsgId`, RabbitMQ `message_id`, Service Bus `MessageId`, for files
name + modification time + size). Processed
ids are stored in PostgreSQL (table `CAMEL_MESSAGEPROCESSED`, created at start-up) and deleted after
`omb.idempotency.retention` (default `7d`). Messages without an id are never treated as duplicates.

| Setting | Default |
|---|---|
| `OMB_DB_URL` | `jdbc:postgresql://localhost:5432/omb` |
| `OMB_DB_USER` / `OMB_DB_PASSWORD` | `omb` / `omb-secret` |
| `omb.idempotency.retention` | `7d` |
| `omb.idempotency.cleanup-interval` | `1h` |

### Configuration source: files or database

`omb.config.source` decides where the routes and the named connections (SMB, Service Bus, RabbitMQ,
IBM MQ) come from; the default RabbitMQ and IBM MQ connections always come from the deployment
settings and can be switched off there (see *Without a default RabbitMQ or IBM MQ connection*):

- `file` (default): from the configuration files as above, for example the Helm value `config`
  kept in Git. Changes are rolled out like any other configuration change; at runtime the
  configuration can be exported and validated, but not changed.
- `database`: stored as versions in PostgreSQL (table `OMB_CONFIG_VERSION`). Admins change it at
  runtime through the API (and, later, the web UI). On the first start, when the table holds no
  version yet, the `omb.routes` and named connections of `omb.config.seed-file` (for example
  `file:/config/application.yml`) become version 1; afterwards the files are ignored.

A change in database mode is validated first (unknown keys, wrong values, plain-text passwords)
and then applied without a restart: only added, changed and removed routes are stopped (messages in
progress are finished), rebuilt and started; a route also counts as changed when a named
connection it uses changed (it then runs on a new connection, and the old one is closed once no
route uses it). All other routes keep running. If a route cannot start, the previous routes are put
back and the change is refused with HTTP 409. Every applied change becomes a new version with user,
time, comment and diff, and is written to the audit log; any earlier version can be restored as a
new version.

Stored configurations are not resolved by Spring. `${...}` is only allowed for the passwords of SMB,
RabbitMQ and IBM MQ connections and for Service Bus connection strings and must name a variable from
the Kubernetes Secret, e.g.
`password: ${OMB_SMB_NAS_PASSWORD}`; plain passwords, plain connection strings and defaults such as `${OMB_SMB_PASSWORD:omb-secret}` are refused. Camel expressions in
`filter`, `transform` and `file-name` can be written as `${...}` or `$simple{...}`.

The API is for admins. Browser sessions send the CSRF token; scripts authenticate with a bearer
token from the identity provider (recommended) or with HTTP Basic and a local user
(`omb.ui.users`); see *API access for scripts* below:

| Request | Purpose |
|---|---|
| `GET /api/config?format=yaml\|json` | Active configuration (passwords that are not references are masked) |
| `GET /api/config/schema` | JSON schema (draft 2020-12) for editors and CI checks |
| `GET /api/config/mode` | `source`, `editable` and the active version |
| `POST /api/config/validate` | Body YAML or JSON (by `Content-Type`): `valid`, `errors`, `diff` and `changes` against the active version |
| `PUT /api/config?comment=...` | Validate, apply and store as a new version (400 with `errors`, 409 in file mode or when a route cannot start) |
| `GET /api/config/versions`, `GET /api/config/versions/{n}` | Version list; one version with content and diff |
| `POST /api/config/versions/{n}/restore` | Apply version `n` again as a new version |
| `POST /api/config/test` | Connection test for a configuration: one result per endpoint (queue, exchange or share exists) |

Export the configuration, edit `omb.yaml`, then validate and apply it:

```sh
curl -u ada:$PASSWORD http://localhost:8080/api/config > omb.yaml
```

```sh
curl -u ada:$PASSWORD -H 'Content-Type: application/yaml' --data-binary @omb.yaml \
     http://localhost:8080/api/config/validate
curl -u ada:$PASSWORD -X PUT -H 'Content-Type: application/yaml' --data-binary @omb.yaml \
     'http://localhost:8080/api/config?comment=new+route+for+invoices'
```

#### API access for scripts

**Bearer tokens** (recommended): a script or CI job gets a token from the customer's identity
provider with the OAuth2 client credentials flow and sends it as `Authorization: Bearer <token>`.
The bridge stores no API secrets, and access is granted and revoked at the identity provider. Set
the issuer and the audience of tokens meant for the bridge (Helm values `api.jwt.issuerUri` and
`api.jwt.audiences`):

```yaml
spring:
  security:
    oauth2:
      resourceserver:
        jwt:
          issuer-uri: https://keycloak.example.com/realms/acme
          audiences: [omb-api]        # required: tokens for other applications are refused
```

The token's roles or groups are mapped like those of a web UI login (`omb.ui.oidc.*`), so the
client needs the admin role for the configuration API. The audit log names the client (Keycloak:
`service-account-<client>`; Entra ID: the client id). Successful token requests are not logged as
logins; refused tokens are, as user `bearer token` and without the token.

- **Keycloak**: a confidential client with "Service accounts roles" on, the realm role `omb-admin`
  for its service account, a "User Realm Role" mapper into the access token and an "Audience"
  mapper that adds `omb-api`.
- **Microsoft Entra ID**: an app registration for the bridge that exposes an application ID URI
  (e.g. `api://omb`, the audience) and an app role `omb-admin`; a second app registration for the
  script, granted that app role, gets its token with the scope `api://omb/.default`. Issuer:
  `https://login.microsoftonline.com/<tenant id>/v2.0`.

```sh
TOKEN=$(curl -s -d grant_type=client_credentials -d client_id=omb-deploy -d client_secret=$SECRET   https://keycloak.example.com/realms/acme/protocol/openid-connect/token | jq -r .access_token)
curl -H "Authorization: Bearer $TOKEN" http://localhost:8080/api/config > omb.yaml
```

**HTTP Basic** with a local user stays available for simple setups. Switch it off with
`omb.api.basic-auth: false` (Helm value `api.basicAuth: false`) once scripts use tokens; the web
UI login form is not affected.

In the Helm chart, `configSource: database` sets both settings and seeds from the `config` value.

Admins edit the configuration in the web UI under *Configuration*. The page works on a draft:
the route and SMB forms and the YAML/JSON text change only the draft. *Validate* shows errors or
the changes and the diff to the active version, *Test connections* checks that every queue,
exchange and share exists and can be reached (RabbitMQ passive declarations, IBM MQ open for
browse or put, SMB login; nothing is sent), and *Apply* puts the draft into operation as a new
version with a comment. *Import file* loads a YAML or JSON file into the draft; the export links
download the active configuration. Comments in the text are not kept: the editor writes the
configuration in a canonical form. In file mode the page validates and exports, but does not apply.

The RabbitMQ and IBM MQ connection forms have a TLS section: *off*, *on* or *off, keep settings*
(`enabled: false`), the CA as PEM file or truststore, the client certificate and key or a keystore
for mutual TLS, the password references, *Verify the host name*, and for IBM MQ the cipher suite and
peer name. The connection lists show how each connection uses TLS, also the `default` connections.
When *Test connections* fails because of TLS, it says why in plain words, for example that the
server certificate is not signed by the configured CA, that the host name is not in the server
certificate, that the server requires a client certificate, that the port does not speak TLS, or
what an IBM MQ reason code such as 2397 or 2398 means.

## Web UI

The bridge serves a web UI on its HTTP port (8080):

- **Overview** (role `viewer`): routes with source, target, status and counters (delivered,
  failed, dead letters since the last start), and the state of the RabbitMQ, IBM MQ, database
  and SMB connections. Refreshes every 5 seconds.
- **Stop and start routes** (role `operator`). A stopped route consumes nothing; it stays stopped
  after a restart until it is started again (table `OMB_ROUTE_STATE`).
- **Dead letters** (role `operator`): up to 100 per route with failure details and content;
  resend, delete or download each message. Text is shown as text (the first 64 KB), binary content
  such as a PDF from an SMB share as a hex dump (the first 4 KB); *Download* returns the original
  bytes as a file (under the original SMB file name where known). Every download is written to the
  audit log (`dead-letter.download`), because message content may be confidential.
  Opening the page is audited (`dead-letter.view`). `omb.ui.hide-dead-letter-content: true` hides
  the content, refuses downloads and keeps failure details and headers, e.g. when messages hold
  personal data.
- **Audit log** (role `admin`): logins, failed logins and every change, with user and outcome
  (table `OMB_AUDIT_LOG`).

Roles include the lower ones (`admin` > `operator` > `viewer`). Everything on the web port 8080
needs a login. Probes and metrics are on the management port 8081 (`OMB_MANAGEMENT_PORT`):
`/actuator/health/**`, `/actuator/info` and `/actuator/prometheus` answer without login there, but
health shows only the status; the components with broker hosts and errors need an admin login
(`curl -u <admin>:<password> http://localhost:8081/actuator/health`). Route only port 8080 through
the ingress.

**Local users** are configured under `omb.ui.users` with a slow password hash: `{bcrypt}`,
`{argon2}`, `{pbkdf2}` or `{scrypt}`. Plain text (`{noop}`) and fast hashes such as `{sha256}` are
refused at start:

```yaml
omb:
  ui:
    users:
      - username: ops
        password: "{bcrypt}$2a$10$..."   # e.g. htpasswd -bnBC 10 "" 'secret' | tr -d ':\n'
        roles: [operator]
```

Failed logins of local users (form and HTTP Basic) lock that user name for the client address
after 5 failures, and a client address that tries many user names after 20, both for 15 minutes
(`omb.ui.login.max-failures`, `max-address-failures`, `lock-duration`). A locked form login shows
"Too many failed logins", HTTP Basic gets 429 with `Retry-After`; each lock is audited
(`login.locked`). The lock counts in memory, which fits the single replica; prefer OIDC for people
and keep local users for scripts and emergency access.

**OIDC** (Keycloak, Microsoft Entra ID, ...) is switched on with the standard Spring Boot
properties `spring.security.oauth2.client.registration.<id>.*` and
`spring.security.oauth2.client.provider.<id>.issuer-uri`; the login page then offers
"Log in with <client-name>". Roles come from one or more claims of the ID token or user info,
which can hold roles or groups:

| Setting | Default |
|---|---|
| `omb.ui.oidc.roles-claim` (dots descend, e.g. `realm_access.roles`) | `roles` |
| `omb.ui.oidc.roles-claims`: further claims, e.g. `[roles, groups]` | none |
| `omb.ui.oidc.viewer-role` / `operator-role` / `admin-role` | `omb-viewer` / `omb-operator` / `omb-admin` |
| `omb.ui.oidc.viewer-roles` / `operator-roles` / `admin-roles`: further roles or groups | none |

A role or group in any of the claims grants the bridge role. Each bridge role can name several
roles or groups, so existing groups of a customer's directory can be used without new roles or
attributes. The default names apply only while nothing is configured for a role. Values are
compared exactly (also case); a name with commas, such as an LDAP distinguished name, stays one
value in a YAML list (Helm: one list entry):

```yaml
omb:
  ui:
    oidc:
      roles-claims: [roles, groups]
      admin-roles: ["7f3c1e2a-...-group-object-id"]          # Entra ID: group object ids
      operator-roles: ["/IT/omb-operators"]                  # Keycloak: group path
      viewer-roles: ["CN=OMB-Viewers,OU=Groups,DC=corp,DC=example"]   # ADFS / LDAP DN
```

Users without one of these roles can log in at the provider but are refused by the bridge. The
provider must put the roles or groups into the ID token or the user info:

- **Keycloak**: realm roles with a "User Realm Role" mapper (claim `roles`, or
  `realm_access.roles`), groups with a "Group Membership" mapper (claim `groups`). With "Full group
  path" on, groups arrive as paths: write a sub-group as `/IT/omb-operators`; a top-level group may
  be written without the slash (`omb-admins` matches `/omb-admins`). A group of the same name
  elsewhere in the tree, such as `/Partners/omb-admins`, does not match.
- **Microsoft Entra ID**: app roles arrive in `roles`; groups arrive in `groups` once the app
  registration's token configuration adds the groups claim, as object ids (or as
  `sAMAccountName` for groups synchronized from Active Directory). A user in more than 200 groups
  gets no `groups` claim but a reference to Microsoft Graph ("groups overage"); the bridge does not
  follow it and logs a warning. Let the app registration emit only "Groups assigned to the
  application", or use app roles.
- **ADFS and other providers**: a claim rule that sends the group names, for example as `groups`.

### Branding the web UI

The web UI can carry a customer's name, logo, colors and font. All settings under `omb.branding`
are optional; without them the UI keeps its default look. The bridge reads them once at start-up,
so changes take effect after a restart. Example (`config/branding-example.yml` with the files in
`dev/branding-example`):

```yaml
omb:
  branding:
    title: ACME Message Hub          # navigation bar, tab titles, login page (max. 80 characters)
    assets-dir: /branding            # folder with the files below
    logo: logo.svg                   # .svg, .png, .jpg, .webp, max. 512 KB; shown on the navigation bar color
    logo-dark: logo-dark.svg         # optional logo for dark mode; without it the logo above is used
    show-title-with-logo: false      # when the logo already holds the name
    favicon: favicon.svg             # .svg, .png, .ico, max. 512 KB
    custom-css: custom.css           # extra style sheet, loaded last, max. 256 KB
    colors:                          # #rrggbb
      primary: "#c8102e"             # buttons and links; button text becomes black or white
      nav-background: "#1a1a1a"
      nav-text: "#ffffff"            # optional, default black or white, whichever reads better
      background: "#f7f7f7"
    colors-dark:                     # optional, for dark mode
      primary: "#ff6b81"
    mode: auto                       # auto (follows the system setting), light or dark
    font:
      family: Inter                  # the system font is the fallback
      regular: inter-regular.woff2   # optional .woff2 or .woff files, max. 1 MB each
      bold: inter-bold.woff2
    footer:
      text: ACME Corp · IT Operations
      links:                         # up to 3; https, http or mailto
        - label: Support
          url: https://support.acme.example
      show-version: true             # default true
      powered-by: true               # "Powered by Open Message Bridge", default false
      logo: group.svg                # optional small logo after the text, e.g. of a parent group
      logo-alt: Member of the Example Group   # required with logo: screen readers and tooltip
      logo-url: https://group.example         # optional link of the logo
      logo-dark: group-dark.svg      # optional footer logo for dark mode; without it the logo above is used
    login:
      welcome-text: Only for ACME operators.
    environment:
      label: PROD                    # badge in the navigation bar, login page and tab titles
      color: "#b3261e"               # default gray
      color-dark: "#ffd166"          # optional badge color in dark mode, default: color
```

- Files are served by the bridge under `/branding/assets/...`, open without login because the
  login page shows them. Only the configured files are served, never other files in the folder.
  The bridge loads nothing from external sites, so the UI also works in clusters without internet
  access; this is also why fonts must be files and cannot be a Google Fonts or CDN link.
- The footer logo is shown 22 pixels high on the page background. Without `footer.logo-dark` the
  same logo is shown in light and dark mode, so pick one that reads on both, such as a mid-gray one.
- `logo-dark` and `footer.logo-dark` work like `colors-dark`: they are optional, need `logo` or
  `footer.logo`, and the light logo is shown in dark mode when they are not set. With `mode: auto`
  the browser picks the logo that matches the system setting; with `mode: dark` the dark logos are
  always shown and with `mode: light` never. A dark navigation logo is useful when
  `colors-dark.nav-background` gives the navigation bar a different color in dark mode.
- The same goes for `environment.color-dark`: the badge keeps `environment.color` in dark mode
  unless it is set. Its text is black or white, whichever reads better.
- SVG files are served with a Content-Security-Policy that keeps scripts in them from running.
- The bridge does not start when a color, text, link or file is invalid; the message names the
  setting. Colors with too little contrast for text (below WCAG AA, 4.5:1) start but are logged as
  warnings beginning with `Branding:`.
- In dark mode the primary and navigation colors stay as set under `colors` unless `colors-dark`
  sets its own; the page background uses the built-in dark palette unless `colors-dark.background`
  is set.
- The custom style sheet can change anything else; the theme uses CSS variables such as
  `--primary`, `--nav-bg`, `--nav-fg`, `--bg`, `--surface` and `--font` (see
  `src/main/resources/static/css/omb.css`). It is not checked, so test it with every update.

### Security of the web UI

- **Headers**: a Content-Security-Policy that allows only the bridge's own scripts, styles, fonts and
  images (no inline code, no framing), `Referrer-Policy: same-origin`, a restrictive
  `Permissions-Policy`, `X-Frame-Options: DENY`, `X-Content-Type-Options: nosniff`, and HSTS on
  HTTPS.
- **Behind an ingress** the bridge trusts `X-Forwarded-For` and `X-Forwarded-Proto` only from private
  addresses (the proxy), so it sees the real client address for login locks, the session cookie is
  `Secure` behind TLS and the OIDC redirect URI uses `https`. The ingress must overwrite these
  headers, not pass on what the client sent. The session cookie is `HttpOnly` and `SameSite=Lax`;
  sessions end after 30 idle minutes (`OMB_SESSION_TIMEOUT`, Helm `ui.sessionTimeout`).
- **Audit trail**: every audit entry is also one log line of logger `omb.audit`, with the fields
  `omb.audit.user`, `.action`, `.outcome`, `.route` and `.target` as key-value pairs. With
  `logging.structured.format.console: ecs` the bridge logs JSON that a log collector can forward to
  a SIEM. Keep that copy as the trail of record: the table `OMB_AUDIT_LOG` can be changed by
  whoever owns the database tables.
- **Connection tests** are audited (`config.test`), because they connect to the hosts of a draft
  from inside the cluster. Unexpected API errors answer with a reference to the log line instead of
  the exception text.
- **TLS** without host name verification (`verify-hostname: false`) logs a warning and is named on
  the overview. Only TLS 1.2 and 1.3 are offered.
- **Passwords**: there are no built-in fallback passwords. The database password must come from the
  environment (Kubernetes Secret), or the bridge does not start; an unset RabbitMQ or IBM MQ password
  stays empty, so a bridge whose default connections are switched off needs none.
  `config/dev-local.yml` holds the passwords of the local compose stack.

## Kubernetes

Every [release](https://github.com/tokitaari/omb/releases) publishes the Helm chart as a signed OCI
artifact `oci://ghcr.io/tokitaari/charts/omb` (and attaches it as `omb-<version>.tgz`); its image is
`ghcr.io/tokitaari/omb:<version>`, the chart's default. Install a release:

```sh
kubectl create secret generic omb-credentials \
  --from-literal=RABBITMQ_PASSWORD=... --from-literal=IBMMQ_PASSWORD=... --from-literal=OMB_DB_PASSWORD=...
helm install omb oci://ghcr.io/tokitaari/charts/omb --version 0.3.7 \
  --set secrets.existingSecret=omb-credentials -f my-values.yaml
```

For production, roll it out with GitOps (Argo CD example in `deploy/gitops/argocd`) or with the
Ansible role `tokitaari.omb.omb_kubernetes`; how to choose, how to keep passwords out of Git and how
to verify the chart's signature is described in
[docs/kubernetes-deployment.md](docs/kubernetes-deployment.md).

To run your own build or a mirror instead, build and push the image and set `image.repository`:

```sh
mvn package -DskipTests
docker build -t <registry>/omb:"$(dev/release.sh version)" .
docker push <registry>/omb:"$(dev/release.sh version)"
helm install omb deploy/helm/omb \
  --set image.repository=<registry>/omb --set secrets.existingSecret=omb-credentials \
  -f my-values.yaml
```

The image is hardened: its Java runtime is cut down with `jlink` from Eclipse Temurin 21 to the
modules the bridge needs (listed in `ARG JAVA_MODULES` of the `Dockerfile`; `ImageJavaModulesIT`
fails the build when a new dependency needs another one), on the distroless base
`gcr.io/distroless/base-nossl-debian13:nonroot`, which holds only the C library, time zones and
CA certificates: no shell, no package manager. It runs as user `nonroot` (65532), works with any
other user id, and both base images are pinned by digest. To debug a running pod without a shell,
attach a temporary container: `kubectl debug -it <pod> --image=busybox --target=omb`. To build
behind a registry mirror, pass the same digests, e.g.
`--build-arg JDK_IMAGE=mirror.gcr.io/library/eclipse-temurin:21-jdk@sha256:<digest from the Dockerfile>`.

- Bridge routes and named connections (SMB, Service Bus, RabbitMQ, IBM MQ) go into `config` in the values (see
  `e2e/values-e2e.yaml`). Passwords and connection strings stay in the Secret: list extra keys under
  `secrets.extraEnv` and reference them as `${KEY}` in `config`.
- TLS for RabbitMQ and IBM MQ: list Secrets with certificates under `tls.secrets` (each with
  `secretName` and `mountPath`, mounted read-only, readable for the pod's group only) and refer to
  the files in `rabbitmq.tls`, `ibmmq.tls` or the `tls` of named connections in `config`. Set
  `rabbitmq.port: 5671` for AMQPS.
- Azure workload identity (Service Bus with `namespace`): set `serviceAccountName` to a service
  account annotated with `azure.workload.identity/client-id` and
  `podLabels: {azure.workload.identity/use: "true"}`.
- Exactly one replica with the `Recreate` strategy: each route has a single consumer to keep order,
  so the chart refuses `replicaCount` other than 1.
- OpenShift: the chart detects OpenShift (`openshift: auto`) and then leaves out the fixed user,
  group and fsGroup ids, so the pod runs under the `restricted-v2` security context constraint with
  the ids OpenShift assigns. Set `openshift: true` or `false` to override the detection.
- Ports: the Service has port `http` (8080, web UI and API; the only one for the ingress) and port
  `management` (8081, probes and metrics; keep it inside the cluster).
- Probes on port `management`: liveness `/actuator/health/liveness` (does not depend on brokers), readiness
  `/actuator/health/readiness` (RabbitMQ, IBM MQ, the named connections that routes use and the
  database must be reachable). With `rabbitmq.enabled: false` or `ibmmq.enabled: false` the chart
  sets no connection settings or password for that default connection and readiness does not check
  it, e.g. for a bridge with only SMB shares.
- Metrics: `/actuator/prometheus` on port `management` (per-route counters such as `camel_exchanges_succeeded_total`);
  the Service has Prometheus scrape annotations, `metrics.serviceMonitor.enabled=true` adds a ServiceMonitor.
- Web UI security: `ui.sessionTimeout` (default `30m`), `ui.hideDeadLetterContent` (default
  `false`), `ui.login.maxFailures`, `ui.login.maxAddressFailures` and `ui.login.lockDuration`
  (defaults `5`, `20`, `15m`).
- Alerting: `metrics.prometheusRule.enabled=true` adds a PrometheusRule with alert `OmbDeadLetters`
  (severity `warning`), which fires for a route as soon as a message was dead-lettered within
  `metrics.prometheusRule.window` (default `15m`), and alert `OmbTlsCertificateExpiresSoon`, which
  fires when a TLS certificate of a RabbitMQ or IBM MQ connection expires within
  `metrics.prometheusRule.certificateExpiryDays` (default `14`) or has expired.
- The PostgreSQL database for duplicate detection, route state, audit log and configuration versions
  is either an existing database (`database.url`, `database.username` and `OMB_DB_PASSWORD` in the
  Secret) or the built-in one, see below.
- Database migrations: the bridge creates and updates its tables with Flyway at start-up
  (`db/migration`). An existing database from an earlier version keeps its data and only gets the tables it lacks. By
  default the bridge's user owns the tables. With an existing database, `database.migrationUsername` (password under key
  `OMB_DB_MIGRATION_PASSWORD` in the Secret) makes that user own the tables and run the migrations, and the
  bridge's user only gets the rights it needs: it can read and add audit log entries but not change
  or delete them.
- Hardening: the pod mounts no service account token (`automountServiceAccountToken`, default
  `false`), because the bridge never calls the Kubernetes API. `networkPolicy.enabled=true` adds a
  NetworkPolicy: port `http` only from `networkPolicy.ingressFrom`, port `management` only from
  `networkPolicy.metricsFrom`, and outgoing traffic only to DNS and `networkPolicy.egressPorts`
  (default 5432, 5672, 5671, 1414, 445, 443). Keep passwords in an existing Secret
  (`secrets.existingSecret`): when the chart creates the Secret from values, the passwords end up in
  the values file and the Helm release history, and the install notes warn about it.
- Web UI login: `ui.usersSecret` names a Secret with key `users.yml` (local users, see above);
  `ui.oidc.enabled=true` with `ui.oidc.issuerUri`, `ui.oidc.clientId` and the client secret under
  key `OIDC_CLIENT_SECRET` in the Secret enables OIDC (redirect URI
  `https://<bridge host>/login/oauth2/code/sso`). Expose the UI through your ingress with TLS.
- Web UI branding: `branding.settings` holds the `omb.branding` settings (see "Branding the web
  UI"); `branding.existingConfigMap` names a ConfigMap with the logo, favicon, fonts and custom CSS,
  mounted read-only at `/branding`, for example
  `kubectl create configmap omb-branding --from-file=logo.svg --from-file=favicon.svg` (at most 1 MiB
  in all). Changes to settings restart the pod; after changing the ConfigMap, run
  `kubectl rollout restart deployment/<release>`.

### Built-in PostgreSQL (CloudNativePG)

With `postgresql.enabled: true` the chart creates its own PostgreSQL database instead of using an
existing one. It is run by the [CloudNativePG](https://cloudnative-pg.io) operator, which must be
installed once per Kubernetes cluster (on OpenShift from OperatorHub):

```sh
helm install cnpg cloudnative-pg --repo https://cloudnative-pg.github.io/charts \
  -n cnpg-system --create-namespace
```

```yaml
postgresql:
  enabled: true
  instances: 3          # primary + 2 standbys, automatic failover; 1 for test systems
  storage: {size: 5Gi}  # storageClass: empty for the default
```

- The database cluster is called `<release>-db` and holds database and user `omb`. The bridge connects
  to the primary (`<release>-db-rw`) with TLS and checks the server certificate against the cluster's
  CA (`sslmode=verify-full`). The password is generated by CloudNativePG and read from the Secret
  `<release>-db-app`, so `OMB_DB_PASSWORD` is not needed and `database.*` is ignored.
- With more than one instance each commit waits until a standby has it (`synchronous.dataDurability:
  required`), so a failover never loses stored message ids. While no standby is reachable, writes
  pause and the bridge waits; the messages stay in their source queues. `preferred` keeps writing
  without a standby, at the risk of a duplicate delivery after a failover.
- `helm uninstall` keeps the database and its volumes (`keepOnUninstall: true`); a new install of the
  same release uses them again. Delete the data with `kubectl delete cluster <release>-db`.
- Backups: install the [Barman Cloud plugin](https://cloudnative-pg.io/plugin-barman-cloud/) (it
  needs cert-manager), create an `ObjectStore` for S3, Azure Blob Storage or Google Cloud Storage
  with credentials and retention policy, and set `postgresql.backup.objectStore` to its name. WAL
  files are archived continuously and a base backup runs right away and then on
  `postgresql.backup.schedule` (default daily at 02:00; six fields, the first for seconds).
- Restore (disaster recovery): install into an empty namespace or under a new release with
  `postgresql.recovery.objectStore` (and `recovery.serverName`, the backed-up cluster's name); the
  new cluster starts from the latest backup. To keep backing up into the same object store, give
  it another `backup.serverName`.
- Settings: `instances`, `imageName` (empty for the operator's default), `storage.size`,
  `storage.storageClass`, `resources`, `parameters` (postgresql.conf), `podMonitor.enabled`.

Chart tests: `python3 -m unittest discover -s deploy/helm/omb/tests`.
End-to-end tests in a local [kind](https://kind.sigs.k8s.io/) cluster: `e2e/kind-e2e.sh`, and for the
built-in PostgreSQL `e2e/kind-e2e-postgresql.sh` (installs the CloudNativePG operator).

## Red Hat Enterprise Linux 9 (Podman Quadlet)

On RHEL 9 the bridge runs as the same image, managed by systemd through Podman Quadlet. The Ansible
collection `tokitaari.omb` in [deploy/ansible](deploy/ansible/README.md) installs it: role
`omb_rhel` writes the configuration to `/etc/omb`, stores passwords as Podman secrets, starts
`omb.service` (and, if wanted, PostgreSQL as `omb-postgres.service` with a daily dump), opens
firewalld and switches on `podman auto-update` with rollback to the previous image when a new one
does not become healthy. Needs RHEL 9.5 or later (Podman 5).

```sh
ansible-galaxy collection install 'git+https://github.com/tokitaari/omb.git#/deploy/ansible,0.2.1'
ansible-playbook -i inventory.yml deploy/ansible/playbooks/rhel.yml --ask-vault-pass
```

Tests: `python3 -m unittest discover -s deploy/ansible/tests` and `e2e/rhel-quadlet-e2e.sh`.
The same collection deploys to Kubernetes with the role `omb_kubernetes` (see the Kubernetes section).

## Releases

Releases are listed under [GitHub releases](https://github.com/tokitaari/omb/releases), with the
changes in [CHANGELOG.md](CHANGELOG.md). The jar, the Helm chart, the image
`ghcr.io/tokitaari/omb` and the git tag of a release carry the same version; how a release is
made is described in [docs/releasing.md](docs/releasing.md).

### Try a released image locally

The image needs only PostgreSQL when RabbitMQ and IBM MQ are switched off. Set `OMB_VERSION` to a
released version and run these commands from the root of this repository, so that
`$PWD/config/dev-local.yml` (local users `ada` / `ada-pass`, `otto` / `otto-pass`, `vera` /
`vera-pass`) exists:

```sh
OMB_VERSION=0.2.1
docker network create omb-test
docker run -d --name omb-db --network omb-test -e POSTGRES_DB=omb -e POSTGRES_USER=omb -e POSTGRES_PASSWORD=omb-secret postgres:18.7
docker run -d --name omb --network omb-test -p 8080:8080 -p 8081:8081 \
  -e OMB_DB_URL=jdbc:postgresql://omb-db:5432/omb -e OMB_DB_PASSWORD=omb-secret \
  -e OMB_RABBITMQ_ENABLED=false -e OMB_IBMMQ_ENABLED=false \
  -v "$PWD/config/dev-local.yml:/config/dev-local.yml:ro" \
  -e SPRING_CONFIG_ADDITIONALLOCATION=file:/config/dev-local.yml \
  "ghcr.io/tokitaari/omb:$OMB_VERSION"
curl -s localhost:8081/actuator/health
```

The web UI is at http://localhost:8080. If the mounted file does not exist on the host, Docker
creates an empty folder in its place; the bridge then refuses to start and names the folder in its
log (`docker logs omb`). Remove both containers with `docker rm -f omb omb-db` and the network with
`docker network rm omb-test`.

## Supply chain

- The workflow `.github/workflows/ci.yml` also scans every pull request with
  [Trivy](https://trivy.dev/): the libraries in the jar and the container image. It fails on HIGH
  and CRITICAL vulnerabilities that have a fix. The release workflow runs the same scans before it
  publishes anything. All actions of both workflows are pinned to a commit.
- Each build makes a CycloneDX software bill of materials: it is inside the jar (served by the
  actuator at `/actuator/sbom/application` on port `management` when the `sbom` endpoint is exposed)
  and attached to each GitHub release as `omb-<version>.cdx.json`, covered by `SHA256SUMS`. The
  image carries an SBOM and a provenance attestation.
- Released images are signed with [Sigstore cosign](https://docs.sigstore.dev/) without a key (the
  identity is the release workflow). Check an image before deploying it:

  ```sh
  cosign verify ghcr.io/tokitaari/omb:<version> \
    --certificate-identity-regexp '^https://github.com/tokitaari/omb/\.github/workflows/release\.yml@' \
    --certificate-oidc-issuer https://token.actions.githubusercontent.com
  ```

  The Helm chart `oci://ghcr.io/tokitaari/charts/omb` is signed the same way: the same command with
  `ghcr.io/tokitaari/charts/omb:<version>` checks it.

- Dependabot (`.github/dependabot.yml`) opens weekly pull requests for Maven dependencies, GitHub
  Actions and the container base image. Security updates also need "Dependabot alerts" and
  "Dependabot security updates" switched on under Settings > Code security.
- The base image in the `Dockerfile` is pinned by digest; Dependabot updates the digest.

## Tests

```sh
mvn verify
```

See [docs/testing/test-catalog.md](docs/testing/test-catalog.md) for what each test proves.

Integration tests (`*IT`) start the same container images with Testcontainers, so
Docker must be running. They do not need `docker compose`.

## License

Open Message Bridge is licensed under the [Apache License 2.0](LICENSE); see also [NOTICE](NOTICE).
The image `ghcr.io/tokitaari/omb` carries both files in `/licenses/` and the label
`org.opencontainers.image.licenses=Apache-2.0`. It also contains third-party software under its own
licenses: the Java runtime (Eclipse Temurin, notices in `/opt/java/legal`), the distroless Debian
base (license files in `/usr/share/doc`) and the libraries in `/app/BOOT-INF/lib` (listed in the
SBOM of each release).
