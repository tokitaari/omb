# Configuration reference

This document lists the configuration keys of Open Message Bridge. It tells what each key does.
For step-by-step procedures, refer to the [administration guide](administration-guide.md). For
the installation, refer to the [installation guide](installation-guide.md).

## Contents

- [Routes](#routes)
- [Dead letters](#dead-letters)
- [Message errors](#message-errors)
- [Shared dead-letter queues](#shared-dead-letter-queues)
- [Named RabbitMQ and IBM MQ connections](#named-rabbitmq-and-ibm-mq-connections)
- [Bridge without a default RabbitMQ or IBM MQ connection](#bridge-without-a-default-rabbitmq-or-ibm-mq-connection)
- [TLS for RabbitMQ and IBM MQ](#tls-for-rabbitmq-and-ibm-mq)
- [SMB shares](#smb-shares)
- [SFTP servers](#sftp-servers)
- [Azure Service Bus](#azure-service-bus)
- [Duplicate detection](#duplicate-detection)
- [Message history](#message-history)
- [Configuration source: files or database](#configuration-source-files-or-database)
- [Configuration API](#configuration-api)
- [API access for scripts](#api-access-for-scripts)
- [Web UI](#web-ui)
- [Local users](#local-users)
- [OIDC login](#oidc-login)
- [Branding of the web UI](#branding-of-the-web-ui)
- [Security of the web UI](#security-of-the-web-ui)
- [Helm chart values](#helm-chart-values)
- [Built-in PostgreSQL values](#built-in-postgresql-values)

## Routes

You define routes under `omb.routes`, in a Spring Boot configuration source. For an example, refer
to [config/example-routes.yml](../config/example-routes.yml):

```sh
java -jar target/omb-*.jar \
  --spring.config.additional-location=file:config/example-routes.yml,file:config/dev-local.yml
```

| Key | Meaning |
|---|---|
| `id` | Unique route id |
| `source`, `target` | `type: ibmmq` with `queue`, or `type: rabbitmq` with `queue` (or, as target, `exchange` + `routing-key`); optional `connection` (named connection, see below) |
| `type: smb` | `connection` (name under `omb.smb`) and `directory`; see below |
| `type: sftp` | `connection` (name under `omb.sftp`) and `directory`; see below |
| `type: servicebus` | `connection` (name under `omb.servicebus`) and `queue`, or `topic` (as source with `subscription`); optional `sessions: true`; see below |
| `target.message-format` | IBM MQ only: `mqstr` (default, plain string without RFH2 header, all MQ applications can read it) or `jms` (JMS message with RFH2 header) |
| `filter` | Optional [Camel Simple](https://camel.apache.org/components/latest/languages/simple-language.html) predicate. The route reads and drops messages that do not match |
| `transform` | Optional Camel Simple expression for the new body |
| `redelivery` | `max-redeliveries` (default `-1` = always), `initial-delay` (1s), `max-delay` (1m), exponential back-off; `dead-letter-immediately-on`: your own error classes that go to the dead-letter endpoint immediately (see [Message errors](#message-errors)) |
| `dead-letter` | Endpoint for messages that fail after the last retry. Necessary when `max-redeliveries` is not `-1` |

### The path of a message

The diagram shows what a route does with each message. The route acknowledges the source message
only at the end, after the target or the dead-letter endpoint accepted it.

```mermaid
flowchart TD
    src(["Source: queue, topic,<br/>SMB share or SFTP server"]) --> dup{"Is the source id<br/>in the database?"}
    dup -- "yes: duplicate" --> ack
    dup -- "no" --> flt{"filter matches?"}
    flt -- "no" --> ack
    flt -- "yes" --> tr["transform"]
    tr --> tgt["Send to the target"]
    tgt -- "accepted" --> store["Store the source id"]
    store --> ack(["Acknowledge the source message"])
    tgt -- "failed" --> kind{"Message error?"}
    kind -- "yes" --> dl["Move to the dead-letter endpoint"]
    kind -- "no" --> retry{"Retries left?<br/>(max-redeliveries)"}
    retry -- "yes: wait, then try again" --> tgt
    retry -- "no" --> dl
    dl --> ack
    flt -. "the filter or transform fails:<br/>message error" .-> dl
```

A route with `max-redeliveries: -1` (default) retries until the target accepts the message. The
route does not read the next message while it retries. Thus the order stays the same.

### Camel expressions

Write Camel expressions as `$simple{...}`, for example `$simple{body}` or
`$simple{date:now:yyyyMMdd}`. Spring itself resolves `${...}` in the configuration. Thus Spring
changes expressions such as `${date:now:yyyy}`.

Expressions can use only message data:

- `body`, `header.<name>` (or `headers.<name>`, `header[<name>]`).
- `date:now:...` / `date:header.<name>:...`.
- `messageId`, `exchangeId`, `routeId`, `uuid`, `messageTimestamp`.
- After the body or a header, the string methods in this list:

  `substring`, `toUpperCase`, `toLowerCase`, `trim`, `strip`, `replace`, `length`, `startsWith`,
  `endsWith`, `contains`, `indexOf`, `isEmpty`, `isBlank`, `equals`, `equalsIgnoreCase`,
  `toString`

The bridge refuses all other expressions, for example `${env:...}`, `${sys...}`, `${bean:...}`,
`${exchange...}` or `getClass()`. The reason: with such expressions, a person who edits routes
can read the secrets of the pod or run code.

In file mode, `omb.config.unrestricted-expressions: true` removes the limit. The bridge writes
this to the log at start. Database mode always applies the limit.

### Delivery guarantee

Each route delivers at least one time and in order. The bridge acknowledges a source message
only after one of these events:

- The target confirmed the message: RabbitMQ publisher confirms with `mandatory`, IBM MQ
  transacted sessions, Service Bus send acknowledgement.
- The bridge moved the message to the dead-letter endpoint.

The bridge does not make RabbitMQ queues and exchanges.

### Order after a broken RabbitMQ link

The bridge reads each RabbitMQ source queue as an exclusive consumer. Thus RabbitMQ refuses
other consumers on that queue while the bridge reads it. Tools can still count and read messages
with `basic.get`, for example the *Get messages* button of the RabbitMQ management UI.

The exclusive consumer keeps the order after a broken link:

1. The link breaks. The bridge sees that its connection stopped, but RabbitMQ does not.
2. RabbitMQ keeps the old consumer until the heartbeat timeout. That consumer can hold one
   message that it did not acknowledge.
3. The bridge connects again. RabbitMQ refuses its new consumer while the old consumer exists.
   The bridge tries again each 10 seconds.
4. RabbitMQ closes the old connection and returns the held message to the queue. The new consumer
   then gets that message first.

If the link stays broken for longer than the heartbeat timeout, RabbitMQ removes the old consumer
before the bridge connects again. Then the bridge does not wait. The heartbeat timeout sets the
maximum length of this pause. The bridge asks RabbitMQ for 15
seconds. To change it for all RabbitMQ connections, set `OMB_RABBITMQ_HEARTBEAT` (Helm value
`rabbitmq.heartbeat`), for example `30s`. RabbitMQ uses the lower value of its own setting and
this value.

## Dead letters

When the last retry fails, the bridge moves the message to the `dead-letter` endpoint. The bridge
does not change the message. Then the route continues with the next message. No process works on
dead letters automatically.

```mermaid
flowchart LR
    route["Route"] -- "message error:<br/>immediately" --> dlq[("Dead-letter endpoint<br/>with the ombDeadLetter* headers")]
    route -- "target failed after<br/>the last retry" --> dlq
    dlq -- "Resend (operator):<br/>to the end of the source" --> src["Source of the route"]
    dlq -- "Delete (operator)" --> gone(["Removed"])
    dlq -- "retention expired" --> gone
    src --> route
```


Each dead letter has these headers (RabbitMQ message headers, IBM MQ message properties, Service
Bus application properties):

| Header | Content |
|---|---|
| `ombDeadLetterRoute` | Route id |
| `ombDeadLetterSource` | Where the message came from, for example `ibmmq:DEV.QUEUE.1`, `rabbitmq:orders`, `smb:nas:outbox`, `sftp:partner:out` |
| `ombDeadLetterReason` | Exception class and message of the last failure (maximum 1000 characters) |
| `ombDeadLetterFailedAt` | Time when the message went to the dead-letter endpoint, ISO-8601 UTC |
| `ombDeadLetterAttempts` | Number of delivery attempts |
| `ombDeadLetterKind` | `message-error` (after the first attempt, see [Message errors](#message-errors)) or `retries-exhausted` |

Each dead letter also has `ombDeadLetterId` (unique id). These headers are also possible:

- `ombDeadLetterFileName`, for messages from an SMB share or an SFTP server.
- `ombDeadLetterSessionId`, for messages from a Service Bus session. A resent message goes back
  to that session.

The bridge always writes IBM MQ dead letters in JMS format (with RFH2 header). The setting of
`message-format` has no effect on dead letters, because IBM MQ removes message properties from
plain MQSTR messages.

### Dead letters in a folder

An SMB or SFTP dead-letter directory cannot keep headers. For these, the details are only in the log.

- The file is always directly in the directory, and it is not hidden.
- The bridge replaces each character that is not possible in the name with `%` and its hexadecimal number. This
  applies to `/`, `\`, control characters and a `.` at the start. For SMB, it also applies to `: * ? " < > |` and to a
  `.` or a space at the end. In a Windows device name, the bridge replaces the first letter.
- If the name already has a `%` with two hexadecimal digits after it, the `%` becomes `%25`. Thus different
  names stay different.
- The bridge cuts a name that is longer than 246 bytes, and adds `~` and a hash of the full name.
- If a name already ends with `~` and such a hash, the `~` becomes `%7E`. This also applies if an extension
  follows, for example in `report~0f8fad5b-d9cb-469f-a165-70867728950e.xml`. If the new name is longer than
  246 bytes, the bridge cuts it as in the step before.
- For example, the file `report_10:30.csv` from an SFTP server becomes `report_10%3A30.csv` on an SMB share.
- A resend writes the file to the source with the changed name.
- The bridge ignores symbolic links in an SFTP dead-letter directory, because they can show other files.

### Service Bus as dead-letter endpoint

A Service Bus dead-letter endpoint is a queue without sessions, for example
`dead-letter: {type: servicebus, connection: azure, queue: orders.dlq}`. The bridge sends the
message with `ombDeadLetterId` as `MessageId`.

To take one dead letter from the queue, the bridge receives the queue in order until it gets to
that dead letter. It *defers* the messages before it: they stay in the queue, in the same order,
and the bridge later gets them by their sequence number. Thus the bridge receives each message a
maximum of one time for this action. Resend and delete never use up the max delivery count of the
queue.

You cannot resend dead letters of a route whose source is a Service Bus *topic*, because the
message goes to each subscription. You can only delete them.

### Resend and delete

Dead letters stay in the dead-letter endpoint (queue or directory) until a user resends or deletes
them, or until they expire. The bridge keeps no copy. In the web UI, you can show, download,
resend and delete dead letters. "Resend" sends the message back to the source of the route.

The bridge writes a resent message to the end of the source queue, or into the source directory
with its original file name. Then the route processes it as a new message. Thus it comes after
messages that arrived in the meantime. The bridge removes the message from the dead-letter
endpoint only after the source accepted it.

### Metrics

Each dead letter increases the Prometheus counter `omb_dead_letters_total{route="..."}`. For each
route with a dead-letter endpoint, the counter exists with value 0 from the start.

### Retention

The bridge keeps dead letters until a user resends or deletes them. To delete them after a time,
set `retention` on the dead-letter endpoint, for example
`dead-letter: {type: rabbitmq, queue: orders.dlq, retention: 30d}`.

A job then deletes dead letters that are older than the retention:

- By default, the job runs each hour (`omb.dead-letter-retention.interval`).
- The first run is `omb.dead-letter-retention.initial-delay` after the start (default `5m`).
- The age comes from `ombDeadLetterFailedAt`. If this header is not there, the age comes from the
  time that the endpoint records (IBM MQ put time, RabbitMQ timestamp, file time). The job
  keeps dead letters without one of these times.
- Each run examines a maximum of 1000 dead letters for each route. The next run examines the
  other dead letters.
- The bridge writes each deletion to the audit log (user `system`, action `dead-letter.expire`).
  The counter `omb_dead_letters_expired_total{route="..."}` counts the deletions.
- The web UI shows when each dead letter expires.

## Message errors

Some failures occur because of the message itself. Each retry of such a message fails in the same
way. If a route has a dead-letter endpoint, it moves such a message to the dead-letter endpoint
after the first attempt. It does not change the message. Then it continues with the next message.
This also applies when the route retries other failures without a limit.

These failures are message errors:

- The `filter` or `transform` of the route fails for this message (for example, a field is
  missing).
- The bridge cannot convert the body for the target (type conversion or character set).
- SMB refuses the target file name (empty, or `: * ? " < > | \` and control characters).
- SFTP refuses the target file name (refer to [SFTP as target](#sftp-as-target)).
- The message is too large for the target:
  - IBM MQ reasons 2030 and 2031 (`MAXMSGL` of the queue or queue manager).
  - RabbitMQ `larger than configured max size`.
  - Service Bus *message size exceeded*.

Failures of the environment are not message errors. Examples: a broker that does not run, a
timeout, missing access or a missing queue. These failures occur for each message, and you must
correct them outside the bridge. The bridge retries them as configured.

A route can add its own error classes (full names; subclasses and wrapped causes also count). For
example, this route moves messages for a missing RabbitMQ queue to the dead-letter endpoint
immediately:

```yaml
redelivery:
  max-redeliveries: 5
  dead-letter-immediately-on:
    - io.github.tokitaari.omb.bridge.ReliableRabbitSender$RabbitDeliveryException
```

The bridge refuses an unknown class name when it loads the configuration.

These dead letters have `ombDeadLetterKind: message-error` and `ombDeadLetterAttempts: 1`. The web
UI marks them *Message error, not retried*.

A route without a dead-letter endpoint cannot move the message. Thus it retries the message
again and again. The log then tells one time for each message that the message causes the
failure, and that a dead-letter endpoint can keep the message.

## Shared dead-letter queues

We recommend one dead-letter queue for each route. This is the simplest setup, and the queue
shows immediately which route has problems.

Routes can share one queue for each system, for example several routes with
`dead-letter: {type: ibmmq, queue: OMB.DLQ}`. Routes share a queue when their dead-letter
endpoints have the same system, connection and queue. Notes:

- Service Bus queue names ignore upper and lower case.
- The bridge does not know that two connection names go to the same broker. Thus use the same
  connection name.

```mermaid
flowchart LR
    r1["Route orders"] --> q[("OMB.DLQ")]
    r2["Route invoices"] --> q
    q -- "ombDeadLetterRoute = orders" --> p1["Dead letters of orders"]
    q -- "ombDeadLetterRoute = invoices" --> p2["Dead letters of invoices"]
    q -- "no route header" --> p3["Only counted:<br/>remove with broker tools"]
```

In a shared queue, each route operates only on the dead letters whose `ombDeadLetterRoute` has its
id. This applies to the list, resend, delete and expiry. Thus the `retention` of a route applies
only to its own dead letters. The web UI shows the other routes that share the queue.

Some messages have no route of the shared queue in `ombDeadLetterRoute`. Examples: a person put
the message there manually, or the route was renamed or removed. The bridge does not touch these
messages. The dead-letter page only counts them. Remove them with the tools of the message broker.

A route with its own queue shows all messages in the queue, with or without
`ombDeadLetterRoute`.

IBM MQ filters by route itself (message selector). RabbitMQ and Service Bus cannot filter. Thus,
for each page or action, the bridge reads a maximum of 10,000 messages of the queue and keeps
those of the route. If a shared queue has more messages, the bridge cannot get to the other dead
letters of the route until a user removes earlier messages.

You cannot share an SMB or SFTP dead-letter directory, because a file has no route header. The bridge
refuses a configuration in which two routes use the same directory of the same connection for
dead letters.

## Named RabbitMQ and IBM MQ connections

The default connection has the name `default`. It is the broker in `spring.rabbitmq.*` and the
queue manager in `omb.ibmmq.*`:

- Environment variables: `RABBITMQ_*` and `IBMMQ_*`.
- Helm values: `rabbitmq` and `ibmmq`.

Endpoints without `connection` use the default connection. Thus configurations from before
named connections operate without changes.

You define more brokers and queue managers under `omb.rabbitmq.connections.<name>` and
`omb.ibmmq.connections.<name>`. Endpoints (source, target and dead letter) use them with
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

Rules and behavior:

- Names contain letters, digits, `-` and `_`. You cannot use the name `default`.
- The bridge sets up each named connection like the default connection: IBM MQ with one cached
  connection and transacted sessions, RabbitMQ with publisher confirms.
- The bridge shows, resends and deletes dead letters through the connection of the dead-letter
  endpoint. A resend writes to the source through the connection of the source.
- `ombDeadLetterSource` and the web UI show the connection, for example
  `ibmmq:central:ORDERS.OUT`. Endpoints on the default connection show no connection name.
- Readiness examines the named connections that routes use (health components
  `rabbitConnections` and `ibmmqConnections`). If one of them does not operate, the pod is not
  ready.

## Bridge without a default RabbitMQ or IBM MQ connection

Some bridges connect only SMB shares or Service Bus, or use only named connections. They do not
need a default broker. To turn off the default connections, use these settings (all are `true` by
default):

| Setting | Environment variable | Helm value |
|---|---|---|
| `omb.rabbitmq.enabled: false` | `OMB_RABBITMQ_ENABLED` | `rabbitmq.enabled` |
| `omb.ibmmq.enabled: false` | `OMB_IBMMQ_ENABLED` | `ibmmq.enabled` |

When a default connection is off:

- The bridge does not open it.
- Readiness does not examine it. The health components `rabbit` and `jms` are not shown.
- The editor shows it as *switched off*.
- The bridge refuses endpoints that use it. For configuration files, this occurs at start. In
  the editor or the API, it occurs at validation and when you apply the change. Example message:
  `omb.routes[1].source: uses the default RabbitMQ connection, which is switched off
  (omb.rabbitmq.enabled=false); name a connection under omb.rabbitmq.connections`.
- The connection test shows the same message for such an endpoint.

To add a default connection later, refer to the
[administration guide](administration-guide.md#add-a-rabbitmq-or-ibm-mq-connection).

## TLS for RabbitMQ and IBM MQ

Each RabbitMQ and IBM MQ connection can use TLS:

- A named connection: a `tls` block.
- The default connections: `omb.rabbitmq.tls` and `omb.ibmmq.tls` (Helm values `rabbitmq.tls` and
  `ibmmq.tls`).

Without these settings, a connection is not encrypted.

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
| `ca` | PEM file with the certificate authority to trust (necessary, or `truststore`) |
| `truststore`, `truststore-password` | the same as PKCS12 file |
| `certificate`, `private-key` | PEM files of the client certificate: mutual TLS (optional) |
| `private-key-password` | password of an encrypted private key |
| `keystore`, `keystore-password` | client certificate and key as PKCS12 file, instead of `certificate` and `private-key` |
| `verify-hostname` | examine that the host name agrees with the server certificate (default `true`) |
| `cipher-suite` | IBM MQ only, necessary: the cipher suite for the CipherSpec of the channel, as Java name. For example, `TLS_AES_256_GCM_SHA384` for a channel with CipherSpec `TLS_AES_256_GCM_SHA384`, `ANY_TLS13` or `ANY_TLS12_OR_HIGHER` |
| `peer-name` | IBM MQ only: the distinguished name that the certificate of the queue manager must have (`SSLPEERNAME`) |
| `enabled` | `false` turns off TLS and keeps the settings (default `true`) |

Files and passwords:

- Mount the files from a Kubernetes Secret (Helm value `tls.secrets`, see
  [Helm chart values](#helm-chart-values)). A Secret of type `kubernetes.io/tls`, for example from
  cert-manager, has `ca.crt`, `tls.crt` and `tls.key`.
- Passwords are `${VAR}` references to the Secret, like the connection passwords.
- In database mode, the bridge refuses plain passwords, and the files must exist.
- The bridge uses TLS 1.2 or 1.3. For IBM MQ, it uses the standard Java cipher suite names
  (`com.ibm.mq.cfg.useIBMCipherMappings=false`).

Certificates:

- A connection loads its certificates when it opens. After you renew a certificate, restart the
  bridge, or apply a changed configuration in database mode.
- The gauge `omb_tls_certificate_expiry_seconds` (labels `system`, `connection`, `certificate` =
  `ca` or `client`) shows the seconds until the first loaded certificate of each TLS connection
  expires. After the expiry, the value is negative. The labels of the web UI certificate are `web`,
  `default` and `server` (refer to
  [HTTPS only](installation-guide.md#use-https-only)).
- The alert `OmbTlsCertificateExpiresSoon` of the chart starts 14 days before the expiry.

## SMB shares

You define each share one time under `omb.smb.<name>`. Endpoints use it with `connection: <name>`.

| Key | Meaning |
|---|---|
| `host` | Server name |
| `port` | Default 445 |
| `share` | Share name |
| `username`, `password` | Login. Give the password through an environment variable, for example `password: ${OMB_SMB_PASSWORD}` |
| `domain` | Optional |

### SMB as source

```mermaid
flowchart LR
    poll["Poll the directory<br/>oldest file first"] --> hid{"Hidden file?"}
    hid -- "yes" --> skip(["Ignore"])
    hid -- "no" --> stable{"No change for<br/>stable-for?"}
    stable -- "no: look again<br/>at the next poll" --> poll
    stable -- "yes" --> send["Read the file<br/>and send it"]
    send -- "target accepted" --> move["Move to<br/>.done/yyyy-MM-dd/HH<br/>or delete"]
    move --> ret["done-retention:<br/>delete old day folders"]
```

- Each file in `directory` becomes one message (body = file content). The oldest file comes
  first.
- The bridge reads a file only when it did not change for `stable-for` (default `1s`). For slow
  writers or writers that pause, set a longer time, for example `stable-for: 30s`. A longer
  `stable-for` delays each file by that time.
- The timer of the bridge measures `stable-for`. The bridge compares the size and the time of the
  file only with the values that it saw before. Thus a difference between the clocks of the
  bridge and of the file server has no effect. Before 0.3.9, the bridge did not read a file until
  its own clock was later than the file time.
- An older file that waits also stops the newer files, so the order stays. For example, a file
  that changes stops all newer files until it did not change for `stable-for`. Thus a file that
  never stops changing stops the route. The log shows each file that changed while it waited.
- A folder listing is not a snapshot. When a writer adds files while the bridge lists the folder,
  the listing can skip a file but show a newer file. When a listing skips an older file that the
  bridge saw before and did not read, the bridge asks the file server for this file. If the file is
  there, the newer files wait. If the file server does not answer, the newer files also wait.
- A file can appear after newer files were read and moved. For example, a writer sets an old file
  time, or the listings skipped the file until then. The bridge then reads it after them, and the
  log shows a warning. A longer `stable-for` makes this less frequent: each listing during the wait
  must skip the file.
- The bridge compares its clock with each SMB file server every 5 minutes. The gauge
  `omb_smb_clock_offset_seconds` (label `connection`) shows the server time minus the bridge
  time. A difference of more than 60 s gives a warning in the log and in the health details of
  `smb`. The status stays `UP`. Change the limit with `omb.smb-clock-check.tolerance` and the
  interval with `omb.smb-clock-check.interval`. Use NTP on the bridge host and on the file
  servers. If not, the times in the log and the folders under `.done` are wrong.
- The bridge ignores hidden files (name starts with `.`). Thus a writer must write to a hidden or
  temporary name and change the name when the file is complete. If a writer pauses for longer
  than `stable-for` during an upload, the bridge can read the file too early.
- The bridge moves delivered files to `directory/.done/<yyyy-MM-dd>/<HH>` (`after-read: move`,
  default), or deletes them (`after-read: delete`). The date and the hour (00 to 23) are the time
  of the move, in the time zone of the bridge.
- Each hour has its own folder, because Samba moves a file into a folder with many files slowly.
  In the load test, a move took 71 ms with 26,800 files in the folder and 2 ms with an empty
  folder. On Docker Desktop for Mac, a folder with 16,000 files decreased the speed of a route to
  0.2 files per second.
- A bridge before 0.3.9 moved files to `directory/.done/<yyyy-MM-dd>`, without hour folders.

To delete moved files after a time, set `done-retention` on the source, for example
`source: {type: smb, connection: nas, directory: outbox, done-retention: 30d}` (minimum `1d`). A
job then deletes each day folder, with its hour folders, when its day is older than the
retention:

- By default, the job runs each hour (`omb.done-retention.interval`).
- The first run is `omb.done-retention.initial-delay` after the start (default `5m`).
- The job also deletes files directly in `.done` (moved by a bridge before 0.3.7) when their last
  change is older than the retention.
- The job does not delete other folders in `.done`.
- The bridge writes each deletion to the audit log. The counter `omb_done_files_expired_total`
  counts the deletions.

Without `done-retention`, the bridge keeps all moved files.

### SMB as target

- Each message becomes one file in `directory`.
- The name comes from `file-name` (Camel Simple expression). If there is no `file-name`, the
  bridge uses the source file name. If there is no source file name, it uses
  `<timestamp>-<id>.msg`.
- The bridge writes the file with a hidden temporary name. When the file is complete, it changes
  the name. It replaces a file with the same name.
- `/` makes subdirectories, but a name must stay inside `directory`.
- The bridge refuses these names:
  - Names that contain `: * ? " < > | \` or control characters. With these characters, SMB keeps
    the content in an alternate data stream, and usual readers do not see it.
  - Names that start with `/`, with an empty, `.` or `..` part, or that start with `.omb-tmp-`.
  - Names of a Windows device (`CON`, `NUL`, `COM1`, ...).
- A refused name is a message error: the message goes directly to the dead-letter endpoint.

## SFTP servers

You define each server one time under `omb.sftp.<name>`. Endpoints use it with `connection: <name>`.

```yaml
omb:
  sftp:
    partner:
      host: sftp.partner.example
      username: omb
      private-key: /etc/omb/tls/partner-sftp/id_ed25519
      private-key-password: ${OMB_SFTP_PARTNER_PRIVATE_KEY_PASSWORD}
      host-key: ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAA...
  routes:
    - id: partner-orders
      source: {type: sftp, connection: partner, directory: out/orders}
      target: {type: rabbitmq, queue: orders}
```

| Key | Meaning |
|---|---|
| `host` | Server name |
| `port` | Default 22 |
| `username` | Login |
| `password` | Optional with a `private-key`. Give it through an environment variable, for example `password: ${OMB_SFTP_PARTNER_PASSWORD}` |
| `private-key` | File with the private key of the user, in OpenSSH or PEM format |
| `private-key-password` | For an encrypted private key. Give it through an environment variable |
| `host-key` | Necessary. The public key of the server: type and key, as in a public key file. For more than one key, put a comma between the keys |

If a connection has a private key and a password, the bridge tries the key first.

These rules apply to a user name, a password and a key file name:

- The value cannot contain `{{` or `$simple{`.
- It cannot start with text such as `#bean:` or `#valueAs(`.
- Some combinations of `)`, `}` and `&` are not possible.

If a value is not possible, the route and the connection test show an error.

### Host key of the server

The bridge connects only to a server that has one of the keys in `host-key`. If not, another
computer can take the place of the server and read the files and the password.

1. Get the public host key. Ask the operator of the server, or read it with
   `ssh-keyscan -t ed25519 sftp.partner.example`. This command shows the host name, the type and the key.
2. Compare the fingerprint with the operator of the server. `ssh-keygen -lf <file>` shows the
   fingerprint of a public key file.
3. Write the type and the key into `host-key`, without the host name.

When the operator changes the key, put the new key next to the old key before the change. If the
server has an unknown key, the bridge does not connect, and no file is lost:

- A route from this server waits. The files stay on the server.
- A route to this server tries again. After the last retry (`max-redeliveries`), the message goes to the
  dead-letter endpoint. Correct `host-key`, examine the dead letters and resend them.

The log and the connection test show the fingerprint of the new key, if its type is the same as before.
If the server has only keys of a different type, they show an error without a fingerprint. Then get the
new key as in step 1, and compare it with the operator.

### Directories

- A `directory` without `/` at the start is in the directory in which the user is after the login.
- A `directory` with `/` at the start is an absolute path on the server.
- `..` and `?` are not permitted.
- The bridge makes a directory that does not exist, if the user has the permission.

### SFTP as source

An SFTP source operates as an [SMB source](#smb-as-source). This includes the order, `stable-for`,
hidden files, `after-read`, the folder `.done` and `done-retention`. These points are different:

- SFTP gives the file time in full seconds. Files with the same second come in the sequence of
  their names.
- `stable-for` must be a minimum of `1s` (the default). With less time, a new file with the same
  name, size and second looks like the file before it.
- The user needs the permission to make folders in `directory` and to move files, because of
  `.done`. With `after-read: delete`, the user needs the permission to delete files.
- After two failed polls, the source tries again each 15 seconds. Many servers block a client that
  signs in too frequently.
- The bridge finds a server that does not answer after approximately 45 seconds. Then it connects
  again.
- There is no clock check, because an SFTP server does not show its time.

### SFTP as target

An SFTP target operates as an [SMB target](#smb-as-target): a hidden temporary name, then the final
name. The rules for names are different:

- SFTP permits `: * ? " < > |` and the names of Windows devices.
- The bridge refuses names with a backslash or control characters.
- It also refuses names that start with `/`, with an empty, `.` or `..` part, or that start with
  `.omb-tmp-`.

### Status of SFTP servers

The health component `sftp` shows if the bridge can sign in to each server. It examines each server a
maximum of one time in 30 seconds. An SFTP server that is down does not change the readiness of the
bridge.

## Azure Service Bus

You define each namespace one time under `omb.servicebus.<name>`. Endpoints use it with
`connection: <name>`. Each connection signs in with one of these methods:

- `connection-string`: a shared access signature (SAS) connection string. Give it through an
  environment variable, for example
  `connection-string: ${OMB_SERVICEBUS_AZURE_CONNECTION_STRING}`.
- `namespace`: the fully qualified namespace, for example `contoso.servicebus.windows.net`. The
  bridge signs in with Microsoft Entra ID through the Azure default credential chain. This can be
  workload identity in Kubernetes (see [Helm chart values](#helm-chart-values)), a managed
  identity, or `AZURE_CLIENT_ID` / `AZURE_TENANT_ID` / `AZURE_CLIENT_SECRET`. The identity needs
  the roles *Azure Service Bus Data Receiver* (sources) and *Azure Service Bus Data Sender*
  (targets).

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

### Service Bus as source

- The bridge receives messages with peek-lock, one at a time and without prefetch. Thus it keeps
  the order.
- The bridge completes a message only after the target accepted it, or after the message went to
  the dead-letter endpoint. If the delivery fails, the bridge abandons the message, and Service Bus
  delivers it again.
- The bridge renews the lock while the route retries.
- With `sessions: true` (for queues and subscriptions that require sessions), the bridge
  processes up to 8 sessions in parallel. It keeps the order in each session.
- Service Bus moves a message to its own dead-letter queue after the *max delivery count* of the
  entity. With the retries of the bridge, this occurs only when the dead-letter endpoint of the
  bridge also fails.

### Strict order needs sessions

When a route stops, the bridge gives back a message that it received during the stop. Thus
Service Bus can deliver it again immediately.

But after a crash of the bridge or a network failure, a received message stays locked until its
lock expires (60 s by default). Without sessions, Service Bus gives the newer messages first during
this time. Thus they go before the locked message. With sessions, Service Bus gives no message of a
locked session to a different receiver.

If the order of the messages is important, use queues or subscriptions that require sessions, and
set `sessions: true`.

### Service Bus as target

- The bridge sends a message to the queue or topic. The route waits until Service Bus accepts it.
- The `MessageId` is the id of the message at its source. This is the IBM MQ `MsgId`, the
  RabbitMQ `message_id` or the Service Bus `MessageId`. For files, it is name + modification time +
  size. The application property `omb-source-message-id` has the same value.
- You can turn on *duplicate detection* for the queue or topic. Then Service Bus drops a message
  that the bridge sends a second time, for example after a crash.
- With `sessions: true`, a message keeps its Service Bus session id. Without it, the route id is
  the session.
- The bridge sends text bodies as `text/plain` and other bodies as `application/octet-stream`.
- The bridge does not make queues, topics and subscriptions.

For Service Bus as dead-letter endpoint, refer to
[Service Bus as dead-letter endpoint](#service-bus-as-dead-letter-endpoint).

## Duplicate detection

The bridge removes duplicates by the source message id (IBM MQ `MsgId`, RabbitMQ `message_id`,
Service Bus `MessageId`, for files name + modification time + size).

- A RabbitMQ message without `message_id` can have the header `omb-source-message-id`. Then the
  bridge uses the value of this header. A bridge before 0.3.9 sent this header without a
  `message_id`.
- The bridge stores the ids of processed messages in PostgreSQL (table `CAMEL_MESSAGEPROCESSED`,
  made at start).
- It deletes the ids after `omb.idempotency.retention` (default `7d`).
- Messages without an id are never duplicates.

### RabbitMQ as target

The bridge sends each message to RabbitMQ with a fixed `message_id`. This is the id of the
message at its source, as for [Service Bus as target](#service-bus-as-target). The header
`omb-source-message-id` has the same value. A message without an id at its source gets an id
that is unique to one delivery. A retry of that delivery sends the same id.

A broken link can cause RabbitMQ to keep a message two times:

- The bridge did not get the publisher confirm, and sends the message again.
- The consumer acknowledgement is lost, and RabbitMQ delivers the message again.

Both copies have the same `message_id`. Thus a route that reads the queue delivers the message
only one time.

| Setting | Default |
|---|---|
| `OMB_DB_URL` | `jdbc:postgresql://localhost:5432/omb` |
| `OMB_DB_USER` / `OMB_DB_PASSWORD` | `omb` / `omb-secret` |
| `omb.idempotency.retention` | `7d` |
| `omb.idempotency.cleanup-interval` | `1h` |

## Message history

The bridge records what occurs to each message. With the records, you can tell the owner of an
application what the bridge did with a message. The
[administration guide](administration-guide.md#answer-a-forensic-request) has the procedure.

The records are in the PostgreSQL table `OMB_MESSAGE_EVENT`. The bridge writes one record when it
reads a message, and one record with the result:

| `event` | Meaning |
|---|---|
| `received` | The bridge read the message from its source |
| `delivered` | The target accepted the message |
| `filtered` | The `filter` of the route did not match, so the bridge dropped the message |
| `duplicate` | The bridge delivered the message before, so it dropped the copy |
| `dead-lettered` | The delivery failed, and the dead-letter endpoint accepted the message |
| `resent`, `deleted` | A user resent or deleted the dead letter. `username` has the name of the user |
| `expired` | The bridge deleted the dead letter after its `retention` |

A `received` record without a result has one of these causes:

- The bridge still tries to deliver the message.
- The bridge stopped during the delivery. The source then gives the message to the bridge again,
  and a second pair of records follows. The first delivery possibly reached the target.
- The bridge failed to write the result. The delivery is possibly complete. Look for the record in
  the log of the bridge, and examine the counter `omb_message_history_failed_total`.

The other columns:

| Column | Content |
|---|---|
| `at` | Time from the clock of the bridge |
| `processing_id` | Connects all records of one message that the bridge read one time |
| `route_id`, `source`, `target` | The route and its endpoints at that time |
| `message_id` | The id of the message at its source. For a file: name, modification time and size |
| `target_message_id` | The id at the target. IBM MQ gives a new id. For an SMB or SFTP target: the file name. For `resent`: the new id at the source |
| `correlation_id` | The correlation id of the source message, if it has one |
| `size_bytes` | The size of the source message |
| `attempts` | How often the bridge tried to deliver the message |
| `error` | The class of the error, for example `MessageErrorException` |
| `dead_letter_id` | The id of the dead letter in the web UI |

The records never contain the message body, the headers or the text of an error. An error text can
contain a part of the message. File names and correlation ids can contain personal data.

A dead letter on an SMB share or an SFTP server has its file name as id. It is always directly in the dead-letter directory: the bridge changes characters that are not possible in a name ([details](#dead-letters-in-a-folder)). If two dead letters have the same file name,
the second one overwrites the first one. If the bridge then fails to write the record of the second
one, a resend or a deletion shows the ids of the first one. To prevent this, use a unique
`file-name` for the dead letters.

The delivery is more important than the history. If the bridge cannot write a record within
`write-timeout`, it writes the record to its log and continues. The counter
`omb_message_history_failed_total` increases, and the alert `OmbMessageHistoryGap` starts.

| Setting | Default | Meaning |
|---|---|---|
| `omb.message-history.enabled` | `true` | `false`: the bridge writes no new records |
| `omb.message-history.retention` | `90d` | How long the bridge keeps the records |
| `omb.message-history.cleanup-interval` | `1h` | How often the bridge deletes old records |
| `omb.message-history.write-timeout` | `2s` | The longest time that one record can delay a message |
| `omb.message-history.log` | `false` | `true`: the logger `omb.history` also gets each record, for example for a SIEM |

With 10,000 messages each day, the table needs approximately 1 GB in 90 days, and 3.5 GB in one
year. In a test with generated data, the search for a message id took 2 ms.

The bridge never changes a record. A database administrator can change the table, so it is not
legal proof. For that, send the records to a SIEM with `omb.message-history.log`.

### Search page

- The page *Message history* shows 100 messages at a time, the newest first. The time of a message is
  the time of its first record, usually its receipt.
- The filters for time and text apply to each record of a message. Thus a search also finds a message
  through a later record, for example through its resend. The sequence of the list follows the first
  record that agrees with the filters.
- In the CSV file, `received_utc` is empty if the record of the receipt is missing.
- The search text finds a part of `message_id`, `target_message_id`, `correlation_id` or
  `dead_letter_id`. Capital letters and small letters are equal.
- A deleted route stays in the list while the bridge has records of it.
- The result `No result` shows messages that have only the `received` record.
- A maximum of two searches run at the same time, and PostgreSQL stops a search after 15 seconds. Thus
  a search does not stop the delivery. With 900,000 messages, most searches need less than 4 seconds.
- The CSV file has UTF-8 text and one line for each message. If a cell starts with `=`, `+`, `-` or
  `@`, the file has an apostrophe before it. Without it, a spreadsheet runs the cell as a formula.
- The audit log has the actions `history.search`, `history.view` and `history.export`.

## Configuration source: files or database

`omb.config.source` sets where the routes and the named connections (SMB, SFTP, Service Bus,
RabbitMQ, IBM MQ) come from. The default RabbitMQ and IBM MQ connections always come from the deployment
settings. You can turn them off there (refer to
[Bridge without a default RabbitMQ or IBM MQ connection](#bridge-without-a-default-rabbitmq-or-ibm-mq-connection)).

| Value | Behavior |
|---|---|
| `file` (default) | From the configuration files, for example the Helm value `config` in Git. You deploy changes like all other configuration changes. While the bridge runs, you can export and validate the configuration, but not change it |
| `database` | Versions in PostgreSQL (table `OMB_CONFIG_VERSION`). Admins change it while the bridge runs, through the API or the web UI |

File mode:

```mermaid
flowchart LR
    git["Git: Helm value config"] --> deploy["Deployment"] --> b1["Bridge reads the files<br/>at start"]
    b1 -.-> ro["Web UI and API:<br/>validate and export only"]
```

Database mode:

```mermaid
flowchart LR
    seed["Seed file"] -- "first start: version 1" --> table[("OMB_CONFIG_VERSION")]
    admin["Admin: web UI or API"] -- "validate, apply" --> table
    table -- "new version" --> reload["Stop, build and start<br/>only the changed routes"]
    table -. "restore an earlier version" .-> table
```


In database mode, the first start fills the table. The seed file is `omb.config.seed-file`, for
example `file:/config/application.yml`. When the table has no version, the `omb.routes` and named
connections of the seed file become version 1. After this, the bridge ignores the files.

In the Helm chart, `configSource: database` sets both settings and uses the `config` value as
seed.

### How a change is applied in database mode

1. The bridge validates the change: unknown keys, incorrect values, plain-text passwords.
2. It stops only the added, changed and removed routes. Messages that are in progress finish.
3. It builds these routes again and starts them. A route is also changed when a named connection
   that it uses changed. The route then uses a new connection. The bridge closes the old
   connection when no route uses it.
4. All other routes continue to run.
5. If a route cannot start, the bridge puts back the previous routes. It refuses the change with
   HTTP 409.

Each applied change becomes a new version, with user, time, comment and diff. The bridge writes it
to the audit log. You can restore each earlier version as a new version.

### Passwords in stored configurations

Spring does not resolve stored configurations. Rules:

- `${...}` is permitted only for the passwords of SMB, SFTP, RabbitMQ and IBM MQ connections, and for
  Service Bus connection strings.
- It must be a variable from the Kubernetes Secret, for example
  `password: ${OMB_SMB_NAS_PASSWORD}`.
- The bridge refuses plain passwords, plain connection strings and defaults such as
  `${OMB_SMB_PASSWORD:omb-secret}`.
- Camel expressions in `filter`, `transform` and `file-name` can be `${...}` or `$simple{...}`.

## Configuration API

The API is for admins. Browser sessions send the CSRF token. Scripts use a bearer token from the
identity provider (recommended), or HTTP Basic with a local user (`omb.ui.users`). Refer to
[API access for scripts](#api-access-for-scripts).

| Request | Purpose |
|---|---|
| `GET /api/config?format=yaml\|json` | Active configuration (passwords that are not references are masked) |
| `GET /api/config/schema` | JSON schema (draft 2020-12) for editors and CI checks |
| `GET /api/config/mode` | `source`, `editable` and the active version |
| `POST /api/config/validate` | Body YAML or JSON (by `Content-Type`): `valid`, `errors`, `diff` and `changes` against the active version |
| `PUT /api/config?comment=...` | Validate, apply and store as a new version (400 with `errors`, 409 in file mode or when a route cannot start) |
| `GET /api/config/versions`, `GET /api/config/versions/{n}` | Version list; one version with content and diff |
| `POST /api/config/versions/{n}/restore` | Apply version `n` again as a new version |
| `POST /api/config/test` | Connection test for a configuration: one result for each endpoint (queue, exchange or share exists) |

For the steps to export, change and apply a configuration, refer to the
[administration guide](administration-guide.md#change-the-configuration-with-the-api).

## API access for scripts

### Bearer tokens (recommended)

A script or CI job gets a token from the identity provider of the customer with the OAuth2 client
credentials flow. It sends the token as `Authorization: Bearer <token>`. The bridge stores no API
secrets. You give and remove access at the identity provider.

Set the issuer and the audience of tokens for the bridge (Helm values `api.jwt.issuerUri` and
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

- The bridge maps the roles or groups of the token like those of a web UI login
  (`omb.ui.oidc.*`). Thus the client needs the admin role for the configuration API.
- The audit log shows the client (Keycloak: `service-account-<client>`; Entra ID: the client id).
- The bridge does not write successful token requests as logins. It writes refused tokens as user
  `bearer token`, without the token.

Setup at the identity provider:

- **Keycloak**: a confidential client with "Service accounts roles" on. Its service account has
  the realm role `omb-admin`. The client has a "User Realm Role" mapper into the access token and
  an "Audience" mapper that adds `omb-api`.
- **Microsoft Entra ID**: an app registration for the bridge. It shows an application ID URI (for
  example `api://omb`, the audience) and an app role `omb-admin`. A second app registration for
  the script gets that app role. The script gets its token with the scope `api://omb/.default`.
  Issuer: `https://login.microsoftonline.com/<tenant id>/v2.0`.

### HTTP Basic

HTTP Basic with a local user is available for simple setups. When scripts use tokens, turn it off
with `omb.api.basic-auth: false` (Helm value `api.basicAuth: false`). This has no effect on the
login form of the web UI.

## Web UI

The bridge has a web UI on its HTTP port (8080). The pages and their roles:

| Page | Role | Content |
|---|---|---|
| **Overview** | `viewer` | Routes with source, target, status and counters (delivered, failed, dead letters since the last start), and the state of the RabbitMQ, IBM MQ, database, SMB and SFTP connections. The page refreshes each 5 seconds |
| **Stop and start routes** | `operator` | A stopped route reads no messages. It stays stopped after a restart, until a user starts it again (table `OMB_ROUTE_STATE`) |
| **Dead letters** | `operator` | Up to 100 for each route, with failure details and content. Resend, delete or download each message |
| **Message history** | `operator` | What the bridge did with each message, with filters for route, time, id and result. One page for each message, and an export as CSV (see [Message history](#message-history)) |
| **Users** | `admin` | Local users: add, change the role or password, block, delete. Test of the user access. Last logins of external users |
| **Audit log** | `admin` | Logins, failed logins, each change and each search of the message history, with user and result (table `OMB_AUDIT_LOG`) |
| **Configuration** | `admin` | The configuration editor (see the [administration guide](administration-guide.md#change-the-configuration-in-the-web-ui)) |

A role includes the lower roles (`admin` > `operator` > `viewer`).

The diagram shows how persons and scripts log in and which pages each role opens:

```mermaid
flowchart LR
    person["Person in a browser"] -- "OIDC login" --> idp["Identity provider<br/>Keycloak, Entra ID, ADFS"]
    person -- "login form" --> local["Local users<br/>omb.ui.users, web UI"]
    script["Script or CI job"] -- "Bearer token<br/>(client credentials)" --> idp
    script -. "HTTP Basic<br/>(can be turned off)" .-> local
    idp -- "roles or groups<br/>in the token" --> map{"Bridge role"}
    local --> map
    map --> v["viewer:<br/>Overview"]
    map --> o["operator:<br/>stop and start routes,<br/>dead letters, message history"]
    map --> a["admin:<br/>users, audit log, configuration,<br/>configuration API"]
```


### Dead-letter content

- The page shows text content as text (maximum 64 KB).
- It shows binary content as a hex dump (maximum 4 KB), for example a PDF file from an SMB share.
- *Download* gives the original bytes as a file. Where the original file name is known, the
  file has that name.
- The bridge writes each download to the audit log (`dead-letter.download`), because message
  content can be confidential. It also writes each view of the page (`dead-letter.view`).
- `omb.ui.hide-dead-letter-content: true` hides the content and refuses downloads. The page
  continues to show failure details and headers. Use it, for example, when messages contain
  personal data.

### Ports

- All pages and the API on the web port 8080 need a login.
- Probes and metrics are on the management port 8081 (`OMB_MANAGEMENT_PORT`).
- On the management port, `/actuator/health/**`, `/actuator/info` and `/actuator/prometheus`
  answer without login. But health shows only the status. The components with broker hosts and
  errors need an admin login
  (`curl -u <admin>:<password> http://localhost:8081/actuator/health`).
- Route only port 8080 through the ingress.

## Local users

Admins can add local users in the web UI (refer to
[Manage users in the web UI](administration-guide.md#manage-users-in-the-web-ui)). These users need no
setting. A user in the configuration has priority over a user of the web UI with the same name.

You configure other local users under `omb.ui.users`, with a slow password hash: `{bcrypt}`,
`{argon2}`, `{pbkdf2}` or `{scrypt}`. The bridge refuses plain text (`{noop}`) and fast hashes
such as `{sha256}` at start:

```yaml
omb:
  ui:
    users:
      - username: ops
        password: "{bcrypt}$2a$10$..."   # e.g. htpasswd -bnBC 10 "" 'secret' | tr -d ':\n'
        roles: [operator]
```

Login locks for local users (form and HTTP Basic):

- After 5 failed logins, the bridge locks that user name for the client address.
- After 20 failed logins from one client address with different user names, the bridge locks the
  client address.
- Each lock stays for 15 minutes.
- Settings: `omb.ui.login.max-failures`, `max-address-failures`, `lock-duration`.
- A locked form login shows "Too many failed logins". HTTP Basic gets 429 with `Retry-After`.
  The bridge writes each lock to the audit log (`login.locked`).
- The bridge counts the failures in memory. This is correct for the single replica.

Use OIDC for persons. Keep local users for scripts and emergency access.

## OIDC login

You turn on OIDC (Keycloak, Microsoft Entra ID, ...) with the standard Spring Boot properties
`spring.security.oauth2.client.registration.<id>.*` and
`spring.security.oauth2.client.provider.<id>.issuer-uri`. The login page then shows
"Log in with <client-name>".

The roles come from one or more claims of the ID token or user info. These claims can contain
roles or groups:

| Setting | Default |
|---|---|
| `omb.ui.oidc.roles-claim` (dots go down one level, for example `realm_access.roles`) | `roles` |
| `omb.ui.oidc.roles-claims`: more claims, for example `[roles, groups]` | none |
| `omb.ui.oidc.viewer-role` / `operator-role` / `admin-role` | `omb-viewer` / `omb-operator` / `omb-admin` |
| `omb.ui.oidc.viewer-roles` / `operator-roles` / `admin-roles`: more roles or groups | none |

Rules:

- A role or group in one of the claims gives the bridge role.
- Each bridge role can have several roles or groups. Thus you can use the groups of the customer
  directory. You do not need new roles or attributes.
- The default names apply only when you configure nothing for a role.
- The bridge compares values exactly (also upper and lower case).
- A name with commas, such as an LDAP distinguished name, stays one value in a YAML list (Helm:
  one list entry).

```yaml
omb:
  ui:
    oidc:
      roles-claims: [roles, groups]
      admin-roles: ["7f3c1e2a-...-group-object-id"]          # Entra ID: group object ids
      operator-roles: ["/IT/omb-operators"]                  # Keycloak: group path
      viewer-roles: ["CN=OMB-Viewers,OU=Groups,DC=corp,DC=example"]   # ADFS / LDAP DN
```

Users without one of these roles can log in at the provider, but the bridge refuses them. The
provider must put the roles or groups into the ID token or the user info:

- **Keycloak**: realm roles with a "User Realm Role" mapper (claim `roles`, or
  `realm_access.roles`). Groups with a "Group Membership" mapper (claim `groups`). With "Full
  group path" on, groups are paths: write a sub-group as `/IT/omb-operators`. You can write a
  top-level group without the slash (`omb-admins` agrees with `/omb-admins`). A group with the
  same name at a different position in the tree, such as `/Partners/omb-admins`, does not agree.
- **Microsoft Entra ID**: app roles are in `roles`. Groups are in `groups` when the token
  configuration of the app registration adds the groups claim. Groups are object ids, or
  `sAMAccountName` for groups synchronized from Active Directory. A user in more than 200 groups
  gets no `groups` claim, but a reference to Microsoft Graph ("groups overage"). The bridge does
  not follow this reference. It writes a warning to the log. Set the app registration to send
  only "Groups assigned to the application", or use app roles.
- **ADFS and other providers**: a claim rule that sends the group names, for example as `groups`.

## Branding of the web UI

The web UI can show the name, logo, colors and font of a customer. All settings under
`omb.branding` are optional. Without them, the UI keeps its default appearance. The bridge reads
them one time at start. Thus changes take effect after a restart.

Example (`config/branding-example.yml` with the files in `dev/branding-example`):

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

Files:

- The bridge serves the files under `/branding/assets/...`, without login, because the login page
  shows them. It serves only the configured files, never other files in the folder.
- The bridge loads nothing from external sites. Thus the UI also operates in clusters without
  internet access. For the same reason, fonts must be files. A Google Fonts or CDN link is not
  possible.
- The bridge serves SVG files with a Content-Security-Policy. Thus scripts in SVG files do not
  run.

Logos and colors in dark mode:

- The footer logo is 22 pixels high on the page background. Without `footer.logo-dark`, the same
  logo shows in light and dark mode. Thus use a logo that is easy to read on both, for example a
  mid-gray logo.
- `logo-dark` and `footer.logo-dark` operate like `colors-dark`. They are optional and need
  `logo` or `footer.logo`. When they are not set, the light logo shows in dark mode.
- With `mode: auto`, the browser uses the logo for the system setting. With `mode: dark`, the dark
  logos always show. With `mode: light`, they never show.
- A dark navigation logo is useful when `colors-dark.nav-background` gives the navigation bar a
  different color in dark mode.
- `environment.color-dark` operates in the same way. When it is not set, the badge keeps
  `environment.color` in dark mode. The badge text is black or white, the color that is easier to
  read.
- In dark mode, the primary and navigation colors stay as set under `colors`, unless
  `colors-dark` sets its own colors. The page background uses the built-in dark colors, unless
  `colors-dark.background` is set.

Validation:

- The bridge does not start when a color, text, link or file is not correct. The message shows
  the setting.
- Colors with too little contrast for text (less than WCAG AA, 4.5:1) do not stop the start. The
  bridge writes warnings that start with `Branding:` to the log.
- The bridge does not examine the custom style sheet. Thus test it after each update.

### Custom style sheet

The bridge loads the file of `custom-css` last. Thus it can change all parts of the web UI. First use
the settings above, because the bridge examines them and calculates text colors that are easy to read.

The [original style sheet](../src/main/resources/static/css/omb.css) shows all rules and variables. On
a bridge, it is at `/css/omb.css`. The example file
[`custom.css`](../dev/branding-example/custom.css) has these examples. The first one is active, and
the others are comments:

| Example | Rule |
|---|---|
| Line below the navigation bar | `.nav { border-bottom: 3px solid var(--primary); }` |
| Wider page | `main { max-width: 1500px; }` |
| Larger logo in the navigation bar | `.nav .logo { height: 40px; max-width: 280px; }` |
| Larger logo on the login page | `.login .logo { max-height: 72px; max-width: 300px; }` |
| Square buttons and cards | `.button, .card { border-radius: 0; }` |
| Smaller table rows | `th, td { padding: 4px 8px; }` |
| Footer on the left side | `.footer { justify-content: flex-start; }` |

These variables have no setting in `omb.branding`. Change them in the style sheet:

| Variable | Use |
|---|---|
| `--fg`, `--muted` | Normal text and gray text |
| `--line` | Borders |
| `--surface`, `--surface-2` | Background of cards and tables, and of table headers |
| `--code-bg` | Background of message contents |
| `--ok`, `--ok-bg` | Text and background of the status "up" |
| `--bad`, `--bad-bg` | Text and background of the status "down" and of errors |
| `--warn-fg`, `--warn-bg` | Text and background of warnings |
| `--secondary-bg` | Buttons that are less important |

A rule for `:root` changes a variable only in light mode, because the dark mode has its own values. For
dark mode, also write these rules:

```css
:root { --line: #b8c2d0; }
/* mode: auto */
@media (prefers-color-scheme: dark) {
  :root:not([data-theme=light]) { --line: #46536a; }
}
/* mode: dark */
:root[data-theme=dark] { --line: #46536a; }
```

- The names of the classes and variables can change in a new version. Compare your file with the
  original style sheet after an update.
- The style sheet cannot load files from other sites. It can use only the files that `omb.branding`
  names.
- After a change to the file, run `omb-install install` again, or restart the bridge.

## Security of the web UI

- **Headers**: the bridge sends these headers:
  - A Content-Security-Policy that permits only the scripts, styles, fonts and images of the
    bridge (no inline code, no framing).
  - `Referrer-Policy: same-origin` and a restrictive `Permissions-Policy`.
  - `X-Frame-Options: DENY` and `X-Content-Type-Options: nosniff`.
  - HSTS on HTTPS.
- **HTTPS without a proxy**: on Linux, the installer and the role `omb_rhel` can turn on HTTPS in the
  bridge itself (refer to [HTTPS only](installation-guide.md#use-https-only)). They set the Spring Boot
  bundle `spring.ssl.bundle.pem.web` and `server.ssl.bundle=web`.
- **Behind an ingress**: the bridge trusts `X-Forwarded-For` and `X-Forwarded-Proto` only from
  private addresses (the proxy). Thus it sees the real client address for login locks, the
  session cookie is `Secure` behind TLS, and the OIDC redirect URI uses `https`. The ingress must
  replace these headers. It must not send on the headers from the client.
- **Session**: the session cookie is `HttpOnly` and `SameSite=Lax`. Sessions end after 30
  minutes without activity (`OMB_SESSION_TIMEOUT`, Helm `ui.sessionTimeout`).
- **Audit trail**: the bridge also writes each audit entry as one log line of the logger
  `omb.audit`. The line has the fields `omb.audit.user`, `.action`, `.outcome`, `.route` and
  `.target` as key-value pairs. With `logging.structured.format.console: ecs`, the bridge writes
  JSON logs that a log collector can send to a SIEM. Keep that copy as the official trail. The
  owner of the database tables can change the table `OMB_AUDIT_LOG`.
- **Connection tests**: the bridge writes them to the audit log (`config.test`), because they
  connect to the hosts of a draft from inside the cluster.
- **API errors**: an unexpected API error answers with a reference to the log line, not with the
  exception text.
- **TLS**: TLS without host name verification (`verify-hostname: false`) writes a warning to the
  log. The overview shows it. The bridge offers only TLS 1.2 and 1.3.
- **Passwords**: there are no built-in default passwords. The database password must come from
  the environment (Kubernetes Secret). If it does not, the bridge does not start. An unset
  RabbitMQ or IBM MQ password stays empty. Thus a bridge without default connections needs no
  broker password. `config/dev-local.yml` has the passwords of the local compose stack.

## Helm chart values

The chart describes all values in `deploy/helm/omb/values.yaml`. This section tells what the
most important values do.

| Topic | Values and behavior |
|---|---|
| Routes and connections | Bridge routes and named connections (SMB, SFTP, Service Bus, RabbitMQ, IBM MQ) go into `config` (see `e2e/values-e2e.yaml`). Passwords and connection strings stay in the Secret: add more keys under `secrets.extraEnv` and use them as `${KEY}` in `config` |
| Secret | `secrets.existingSecret` names an existing Secret. If the chart makes the Secret from values, the passwords are in the values file and in the Helm release history. The install notes then show a warning |
| TLS | Add Secrets with certificates under `tls.secrets`, each with `secretName` and `mountPath`. The chart mounts them read-only, readable only for the group of the pod. This is also for the private keys of SFTP connections. Use the files in `rabbitmq.tls`, `ibmmq.tls` or the `tls` of named connections in `config`. Set `rabbitmq.port: 5671` for AMQPS |
| Default connections | `rabbitmq.enabled: false` or `ibmmq.enabled: false`: the chart sets no connection settings or password for that default connection, and readiness does not examine it. For example, use this for a bridge with only SMB shares |
| Azure workload identity | For Service Bus with `namespace`: set `serviceAccountName` to a service account with the annotation `azure.workload.identity/client-id`, and set `podLabels: {azure.workload.identity/use: "true"}` |
| Replicas | Exactly one replica with the `Recreate` strategy. Each route has a single consumer to keep the order. Thus the chart refuses a `replicaCount` other than 1 |
| OpenShift | The chart finds OpenShift (`openshift: auto`). It then does not set the user, group and fsGroup ids. Thus the pod runs under the `restricted-v2` security context constraint with the ids that OpenShift gives. Set `openshift: true` or `false` to override this |
| Ports | The Service has port `http` (8080, web UI and API; the only port for the ingress) and port `management` (8081, probes and metrics; keep it inside the cluster) |
| Probes | On port `management`: liveness `/actuator/health/liveness` (does not depend on brokers), readiness `/actuator/health/readiness` (RabbitMQ, IBM MQ, the named connections that routes use, and the database must be available) |
| Metrics | `/actuator/prometheus` on port `management` (counters for each route, such as `camel_exchanges_succeeded_total`). The Service has Prometheus scrape annotations. `metrics.serviceMonitor.enabled=true` adds a ServiceMonitor |
| Alerts | `metrics.prometheusRule.enabled=true` adds a PrometheusRule with four alerts. `OmbDeadLetters` (severity `warning`) starts for a route when a message went to the dead-letter endpoint within `metrics.prometheusRule.window` (default `15m`). `OmbTlsCertificateExpiresSoon` starts when a TLS certificate of a RabbitMQ or IBM MQ connection expires within `metrics.prometheusRule.certificateExpiryDays` (default `14`), or has expired. `OmbSmbClockOffset` starts when the clock of an SMB file server differs from the bridge clock by more than `metrics.prometheusRule.smbClockOffsetSeconds` (default `60`) for 15 minutes. `OmbMessageHistoryGap` starts when records are missing in the message history |
| Message history | `messageHistory.enabled` (default `true`) and `messageHistory.retention` (empty: `90d`), see [Message history](#message-history). For one year, also increase `postgresql.storage.size` |
| Database | The PostgreSQL database for duplicate detection, message history, route state, audit log and configuration versions. Use an existing database (`database.url`, `database.username` and `OMB_DB_PASSWORD` in the Secret) or the built-in database (see [Built-in PostgreSQL values](#built-in-postgresql-values)) |
| Database migrations | The bridge makes and updates its tables with Flyway at start (`db/migration`). An existing database from an earlier version keeps its data and gets only the missing tables. By default, the user of the bridge owns the tables. With an existing database, `database.migrationUsername` (password under the key `OMB_DB_MIGRATION_PASSWORD` in the Secret) makes that user own the tables and run the migrations. The user of the bridge then gets only the rights that it needs: it can read and add audit log entries, but not change or delete them. It can add and delete records of the message history, but not change them |
| Hardening | The pod mounts no service account token (`automountServiceAccountToken`, default `false`), because the bridge does not use the Kubernetes API. `networkPolicy.enabled=true` adds a NetworkPolicy: port `http` only from `networkPolicy.ingressFrom`, port `management` only from `networkPolicy.metricsFrom`, and outgoing traffic only to DNS and `networkPolicy.egressPorts` (default 5432, 5672, 5671, 1414, 445, 443) |
| Web UI login | `ui.usersSecret` names a Secret with the key `users.yml` (local users). `ui.oidc.enabled=true` with `ui.oidc.issuerUri`, `ui.oidc.clientId` and the client secret under the key `OIDC_CLIENT_SECRET` in the Secret turns on OIDC (redirect URI `https://<bridge host>/login/oauth2/code/sso`) |
| Web UI security | `ui.sessionTimeout` (default `30m`), `ui.hideDeadLetterContent` (default `false`), `ui.login.maxFailures`, `ui.login.maxAddressFailures` and `ui.login.lockDuration` (defaults `5`, `20`, `15m`) |
| Web UI branding | `branding.settings` has the `omb.branding` settings (see [Branding of the web UI](#branding-of-the-web-ui)). `branding.existingConfigMap` names a ConfigMap with the logo, favicon, fonts and custom CSS. The chart mounts it read-only at `/branding`. `branding.existingConfigMaps` is a list of more ConfigMaps with files. Use it when all files together have more than 1 MiB. The ConfigMap can also have a file `branding.yml` with `omb.branding` settings. The settings in `branding.settings` have priority. A change to `branding.settings` restarts the pod |
| API | `api.jwt.issuerUri`, `api.jwt.audiences`, `api.basicAuth` (see [API access for scripts](#api-access-for-scripts)) |
| Configuration source | `configSource: database` (see [Configuration source](#configuration-source-files-or-database)) |

## Built-in PostgreSQL values

With `postgresql.enabled: true`, the chart makes its own PostgreSQL database. It does not use an
existing database. The [CloudNativePG](https://cloudnative-pg.io) operator runs the database. For
the installation, refer to the
[installation guide](installation-guide.md#built-in-postgresql-cloudnativepg).

```yaml
postgresql:
  enabled: true
  instances: 3          # primary + 2 standbys, automatic failover; 1 for test systems
  storage: {size: 5Gi}  # storageClass: empty for the default
```

- The database cluster has the name `<release>-db`. It has the database and user `omb`.
- The bridge connects to the primary (`<release>-db-rw`) with TLS. It examines the server
  certificate against the CA of the cluster (`sslmode=verify-full`).
- CloudNativePG makes the password. The bridge reads it from the Secret `<release>-db-app`. Thus
  `OMB_DB_PASSWORD` is not necessary, and the chart ignores `database.*`.
- With more than one instance, each commit waits until a standby has it
  (`synchronous.dataDurability: required`). Thus a failover never loses stored message ids. When
  no standby is available, writes stop and the bridge waits. The messages stay in their source
  queues. With `preferred`, writes continue without a standby. Then a duplicate delivery after a
  failover is possible.
- `helm uninstall` keeps the database and its volumes (`keepOnUninstall: true`). A new
  installation of the same release uses them again. To delete the data, use
  `kubectl delete cluster <release>-db`.
- Other settings: `instances`, `imageName` (empty for the default of the operator),
  `storage.size`, `storage.storageClass`, `resources`, `parameters` (postgresql.conf),
  `podMonitor.enabled`.
- Backup: `postgresql.backup.objectStore`, `postgresql.backup.schedule`, `backup.serverName`.
  Restore: `postgresql.recovery.objectStore`, `recovery.serverName`. Refer to the
  [administration guide](administration-guide.md#back-up-and-restore).
