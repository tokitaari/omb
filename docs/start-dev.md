# Starting Open Message Bridge for development

This guide takes you from a fresh clone to a running bridge with a web UI login, test messages
and the test suite. Everything here is for local development only: the users, passwords and
connection strings below must never be used anywhere else.

The short version is the *Quick start* in the [README](../README.md#quick-start); this guide explains
each step, the variants and what to do when something does not work.

## 1. Prerequisites

| Tool | Version | Check |
|---|---|---|
| Java (JDK) | 21 | `java -version` |
| Maven | 3.9 or newer | `mvn -version` |
| Docker with Compose | Compose v2 (`docker compose`, not `docker-compose`) | `docker compose version` |

Memory: the base stack (PostgreSQL, RabbitMQ, IBM MQ, Samba) needs about 2 GB, Keycloak about
1 GB more, the Azure Service Bus emulator about 2 GB more and the TLS brokers about 2 GB more. Give Docker Desktop at least 6 GB if
you want everything at once.

The stack uses these ports on `localhost`; stop anything else that uses them:

| Port | Service |
|---|---|
| 8080 | the bridge (web UI, API) |
| 8081 | the bridge (health probes, Prometheus metrics) |
| 5432 | PostgreSQL |
| 5672, 15672 | RabbitMQ (AMQP, management UI) |
| 1414, 9443 | IBM MQ (listener, web console) |
| 1445 | Samba (SMB) |
| 8180 | Keycloak (profile `keycloak`) |
| 5673 | Azure Service Bus emulator (profile `servicebus`) |
| 5671, 15673 | RabbitMQ with TLS (profile `tls`; AMQPS, management UI) |
| 1415, 9444 | IBM MQ with TLS, queue manager `QM3` (profile `tls`; listener, web console) |

The IBM MQ image is pulled from `icr.io`, Keycloak from `mirror.gcr.io` and the Service Bus
emulator from `mcr.microsoft.com`; a company proxy must allow these registries.

**Mac with Apple silicon (M1 and later):** IBM MQ and SQL Server (for the Service Bus emulator)
have no arm64 image, so `docker-compose.yml` runs them as `linux/amd64`. In Docker Desktop, turn
on *Settings > General > Use Rosetta for x86_64/amd64 emulation on Apple Silicon*; without it
they start slowly or not at all. The scripts in `dev/` run with the bash 3.2 that macOS ships.

## 2. Build and test

```sh
git clone https://github.com/tokitaari/omb.git
cd omb
mvn verify
```

`mvn verify` runs all unit tests and integration tests (`*IT`). The integration tests start their
own containers with Testcontainers, so Docker must be running, but `docker compose` is not needed
for them. If the integration tests fail with `Could not find a valid Docker environment` (seen on a
Mac, where `docker` may use a socket of its own context that Testcontainers does not look for),
point Testcontainers to the Docker that `docker` uses, in the same terminal, and run `mvn verify`
again:

```sh
export DOCKER_HOST=$(docker context inspect --format '{{.Endpoints.docker.Host}}')
```

Instead, Docker Desktop can provide the default socket: *Settings > Advanced > Allow the default
Docker socket to be used*.

A full run takes 10 to 15 minutes; the first run takes longer because the images are
pulled.

Faster variants, in this order: only build `target/omb-*.jar`, unit tests only (no
Docker needed), one unit test class, one integration test class:

```sh
mvn package -DskipTests
mvn test
mvn test -Dtest=ConfigCodecTest
mvn verify -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=WebUiIT
```

What each test proves is described in [docs/testing/test-catalog.md](testing/test-catalog.md).

The jar is named after the version in `pom.xml`. After that version changes, run `mvn clean`
once, so that `target/omb-*.jar` matches only the new jar.

## 3. Start the local infrastructure

```sh
docker compose --profile keycloak up -d
docker compose ps
```

Wait until PostgreSQL, RabbitMQ, IBM MQ and Samba show `healthy` and Keycloak shows `Up`; IBM MQ
needs up to a minute, Keycloak about 30 seconds after that. Keycloak is ready when
http://localhost:8180/realms/omb answers.

Profiles add optional services:

| Command | Services |
|---|---|
| `docker compose up -d` | PostgreSQL, RabbitMQ, IBM MQ, Samba |
| `docker compose --profile keycloak up -d` | the above and Keycloak |
| `docker compose --profile keycloak --profile servicebus up -d` | the above and the Service Bus emulator |
| `docker compose --profile tls up -d` | RabbitMQ and IBM MQ with TLS (section 9; create the certificates first) |

Addresses and logins of the services:

| Service | Address | Login |
|---|---|---|
| RabbitMQ management UI | http://localhost:15672 | `omb` / `omb-secret` |
| IBM MQ web console | https://localhost:9443/ibmmq/console (self-signed certificate) | `admin` / `omb-admin` |
| IBM MQ for applications | `localhost(1414)`, queue manager `QM1`, channel `DEV.APP.SVRCONN` | `app` / `omb-secret` |
| SMB share | `//localhost:1445/Shared` | `omb` / `omb-secret` |
| PostgreSQL | `localhost:5432`, database `omb` | `omb` / `omb-secret` |
| Keycloak admin console | http://localhost:8180 | `admin` / `admin` |

RabbitMQ creates the user `omb` and the queues `omb.in`, `omb.out`, `omb.files` and
`omb.to.files` at startup (`dev/rabbitmq/definitions.json`). IBM MQ already has `DEV.QUEUE.1`,
`DEV.QUEUE.2`, `DEV.QUEUE.3` and `DEV.DEAD.LETTER.QUEUE`.

## 4. Start the bridge

```sh
mvn package -DskipTests
java -jar target/omb-*.jar --spring.config.additional-location=\
file:config/example-routes.yml,file:config/dev-local.yml,file:config/dev-oidc.yml
```

The three files add:

| File | Content |
|---|---|
| [config/example-routes.yml](../config/example-routes.yml) | four example routes between IBM MQ, RabbitMQ and the SMB share |
| [config/dev-local.yml](../config/dev-local.yml) | the local web UI users |
| [config/dev-oidc.yml](../config/dev-oidc.yml) | login with the Keycloak of the profile `keycloak` |
| [config/example-smb-only.yml](../config/example-smb-only.yml) | a bridge with only the SMB share: RabbitMQ and IBM MQ switched off, so `docker compose up -d --wait postgres samba` is enough |

The bridge is up when `curl http://localhost:8081/actuator/health` reports `"status":"UP"`.

Without Keycloak, start only `docker compose up -d` and leave out `file:config/dev-oidc.yml`. The
bridge reads the Keycloak configuration at startup and does not start while Keycloak is down.

From the IDE, run `io.github.tokitaari.omb.OmbApplication` with the same
`--spring.config.additional-location=...` as program argument. With Maven:

```sh
SPRING_CONFIG_ADDITIONALLOCATION=file:config/example-routes.yml,file:config/dev-local.yml,file:config/dev-oidc.yml \
  mvn spring-boot:run
```

(`-Dspring-boot.run.arguments` would split the list at its commas.)

## 5. Log in to the web UI

Open http://localhost:8080. Every password is `<name>-pass`.

| User | How | Role | Can |
|---|---|---|---|
| `ada` | local form | admin | everything, including the configuration editor and the audit log |
| `otto` | local form | operator | stop and start routes, resend and delete dead letters |
| `vera` | local form | viewer | read the overview |
| `kim` | "Log in with Keycloak" | admin | as `ada` |
| `kate` | "Log in with Keycloak" | operator | as `otto` |
| `vic` | "Log in with Keycloak" | viewer | as `vera` |
| `nora` | "Log in with Keycloak" | none | Keycloak accepts her, the bridge refuses her with 403 |
| `gus` | "Log in with Keycloak" | operator | as `otto`, through the Keycloak group `/IT/omb-operators` instead of a role |
| `pat` | "Log in with Keycloak" | none | only in `/Partners/omb-operators`, which is not the configured group: refused with 403 |

Logging out of the bridge does not end the Keycloak session, so the next "Log in with Keycloak"
logs in the same user again. To switch Keycloak users, use a private browser window or sign out at
http://localhost:8180/realms/omb/account first.

## 6. Send test messages

**RabbitMQ to IBM MQ** (route `rabbit-to-mq`): publish to `omb.in`, either in the RabbitMQ
management UI (*Queues and Streams* > `omb.in` > *Publish message*) or with curl:

```sh
curl -u omb:omb-secret -H 'content-type: application/json' \
  -X POST http://localhost:15672/api/exchanges/%2F/amq.default/publish \
  -d '{"properties":{},"routing_key":"omb.in","payload":"hello","payload_encoding":"string"}'
```

Read it from IBM MQ `DEV.QUEUE.2`, in the web console or with the sample program in the container:

```sh
docker compose exec ibmmq /opt/mqm/samp/bin/amqsget DEV.QUEUE.2 QM1
```

**IBM MQ to RabbitMQ** (route `mq-to-rabbit`): put a message on `DEV.QUEUE.1` (the route upper-cases
it and drops the body `skip`) and look at `omb.out` in the RabbitMQ management UI (*Get messages*):

```sh
echo hello | docker compose exec -T ibmmq /opt/mqm/samp/bin/amqsput DEV.QUEUE.1 QM1
```

**SMB to RabbitMQ** (route `files-to-rabbit`): upload a file into `outbox`; it arrives in `omb.files`
and the file moves to `outbox/.done/<date of today>`:

```sh
echo hello > /tmp/hello.txt
docker compose cp /tmp/hello.txt samba:/tmp/hello.txt
docker compose exec samba smbclient //localhost/Shared -U omb%omb-secret -c 'cd outbox; put /tmp/hello.txt hello.txt'
```

The bridge creates `outbox` when the route starts. `smbclient` warns `Can't load /etc/samba/smb.conf`;
that is harmless. Upload through SMB as shown: a file copied straight into the container's file
system is not seen over SMB until the next SMB write.

**RabbitMQ to SMB** (route `rabbit-to-files`): publish to `omb.to.files` as above; a file
`delivery-<timestamp>.txt` appears in `inbox` (`smbclient ... -c 'ls inbox/*'`).

The overview at http://localhost:8080 counts delivered and failed messages per route.

### Named RabbitMQ and IBM MQ connections

The local stack has one RabbitMQ broker and one queue manager; they are the connections named
`default`. To try a named connection, define one that points to the same local broker or queue
manager and reference it from a route in `routes.local.yml` (see section 7 for why a file of your
own is needed):

```yaml
omb:
  rabbitmq:
    connections:
      local2:
        host: localhost
        username: omb
        password: ${OMB_RABBITMQ_LOCAL2_PASSWORD}
  ibmmq:
    connections:
      qm1-again:
        queue-manager: QM1
        channel: DEV.APP.SVRCONN
        conn-name: localhost(1414)
        user: app
        password: ${OMB_IBMMQ_QM1_AGAIN_PASSWORD}
  routes:
    - id: named-mq-to-rabbit
      source: {type: ibmmq, connection: qm1-again, queue: DEV.QUEUE.3}
      target: {type: rabbitmq, connection: local2, queue: omb.out}
```

Set both variables to `omb-secret` before you start the bridge:

```sh
export OMB_RABBITMQ_LOCAL2_PASSWORD=omb-secret OMB_IBMMQ_QM1_AGAIN_PASSWORD=omb-secret
```

The overview lists the named connections under *Connections* (`rabbitmq:local2`,
`ibmmq:qm1-again`), and the routes show them in their endpoints, e.g. `ibmmq:qm1-again:DEV.QUEUE.3`.

## 7. Azure Service Bus emulator (optional)

Start the emulator, which needs about 2 GB more memory:

```sh
docker compose --profile keycloak --profile servicebus up -d
```

Its entities come from [dev/servicebus-emulator.json](../dev/servicebus-emulator.json) (queues
`omb.in`, `omb.out`, `omb.sessions`, `omb.dlq`, `omb.dlq.events`, topic `omb.events` with
subscription `omb`); the emulator cannot create entities at runtime.

Route lists are not merged across configuration files: the `omb.routes` of the last file replace
all earlier ones. So copy the example routes into a file of your own (`*.local.yml` files are
ignored by git):

```sh
cp config/example-routes.yml routes.local.yml
```

In `routes.local.yml`, add the emulator connection under `omb:` (next to `smb:`) and the route at
the end of `routes:`:

```yaml
omb:
  servicebus:
    emulator:
      connection-string: ${OMB_SB_CONNECTION}
  # ... smb and the example routes stay as they are ...
  routes:
    # ...
    - id: sb-to-rabbit
      source:
        type: servicebus
        connection: emulator
        queue: omb.in
      target:
        type: rabbitmq
        queue: omb.out
```

Then start the bridge with `routes.local.yml` instead of `config/example-routes.yml` and with the
connection string of the emulator:

```sh
export OMB_SB_CONNECTION='Endpoint=sb://localhost:5673;SharedAccessKeyName=RootManageSharedAccessKey;SharedAccessKey=SAS_KEY_VALUE;UseDevelopmentEmulator=true;'
java -jar target/omb-*.jar --spring.config.additional-location=\
file:routes.local.yml,file:config/dev-local.yml,file:config/dev-oidc.yml
```

The overview then lists five routes. Send a test message to the emulator queue `omb.in`, for
example with the Azure SDK for Python (`pip install azure-servicebus`), and it arrives in the
RabbitMQ queue `omb.out`:

```sh
python3 -c "
import os
from azure.servicebus import ServiceBusClient, ServiceBusMessage
with ServiceBusClient.from_connection_string(os.environ['OMB_SB_CONNECTION']) as client, \\
        client.get_queue_sender('omb.in') as sender:
    sender.send_messages(ServiceBusMessage('hello from Service Bus'))
"
```

The emulator allows at most 1 hour time-to-live and 5 minutes duplicate detection. It starts after
its SQL Server and may restart once while SQL Server is not ready yet; wait until
`docker compose logs servicebus` shows `Emulator Service is Successfully Up!` before you start
the bridge.

## 8. DPCU loopback test setup (optional)

`dev/loopback-setup.sh` creates a test setup in which every message dropped into one SMB share
comes back into another, once through each messaging system:

| Pair | Out | Through | Back |
|---|---|---|---|
| DPCU1 | share `smb_to_DPCU1` | IBM MQ local queue `ibm_to_DPCU1`, read through its alias queue `ibm_from_DPCU1` | share `smb_from_DPCU1` |
| DPCU2 | share `smb_to_DPCU2` | RabbitMQ fanout exchange `rabbit_to_DPCU2`, bound to the queue `rabbit_from_DPCU2` | share `smb_from_DPCU2` |
| DPCU3 | share `smb_to_DPCU3` | Service Bus topic `asb_to_DPCU3`, read through its subscription `asb_from_DPCU3` | share `smb_from_DPCU3` |

RabbitMQ and Service Bus have no queue aliases, so an exchange and a topic stand in for them. The
six routes are in [config/loopback-test.yml](../config/loopback-test.yml). A message goes to a
dead-letter queue on the messaging system of its pair after 3 failed redeliveries. Pairs DPCU1 and
DPCU3 have one dead-letter queue per route (`ibm_dlq_to_DPCU1`, `ibm_dlq_from_DPCU1`,
`asb_dlq_to_DPCU3`, `asb_dlq_from_DPCU3`). The two routes of DPCU2 share `rabbit_dlq_DPCU2`, so
both setups are tested: the dead-letter page of each DPCU2 route shows only that route's dead
letters.

Start the stack (`--wait` returns once IBM MQ, RabbitMQ, Samba and PostgreSQL are healthy), then
create the shares, queues, alias and exchange; the script prints the next steps:

```sh
docker compose --profile servicebus up -d --wait
dev/loopback-setup.sh
```

Before you start the bridge, wait until `docker compose logs servicebus` shows `Emulator Service
is Successfully Up!`.

Start the bridge with the loopback routes:

```sh
export OMB_LOOPBACK_SMB_PASSWORD='omb-secret'
export OMB_LOOPBACK_SB_CONNECTION='Endpoint=sb://localhost:5673;SharedAccessKeyName=RootManageSharedAccessKey;SharedAccessKey=SAS_KEY_VALUE;UseDevelopmentEmulator=true;'
SPRING_CONFIG_ADDITIONALLOCATION=file:config/loopback-test.yml,file:config/dev-local.yml \
  java -jar target/omb-*.jar
```

In a second terminal, send one file per pair and see PASS or FAIL:

```sh
dev/loopback-setup.sh --verify
```

Start the script as shown or with `bash dev/loopback-setup.sh`, also from zsh (the default shell
on macOS); `zsh dev/loopback-setup.sh` or `sh dev/loopback-setup.sh` start it again with bash.

`--verify` drops a file into each `smb_to_DPCUn` share and waits up to 90 seconds
(`VERIFY_TIMEOUT`) until a file with the same content is in `smb_from_DPCUn`; it exits with 1 if
one does not arrive. The file name changes on the way (`<timestamp>-<id>.msg`), because IBM MQ
messages in MQSTR format do not carry the original name.

Other options:

- `--dry-run` prints what the script would do and needs no running containers.
- `--api http://localhost:8080` loads `config/loopback-test.yml` into a bridge that keeps its
  configuration in the database (`--omb.config.source=database`), as a new version that replaces
  all routes. The bridge needs the two `OMB_LOOPBACK_*` variables in its environment. User and
  password come from `OMB_API_USER` and `OMB_API_PASSWORD` (default `ada` / `ada-pass`).

The script is idempotent. The Samba shares exist only as long as the samba container, and the IBM
MQ and RabbitMQ objects only until `docker compose down`, so run it again after the containers were
recreated. The Service Bus entities come from `dev/servicebus-emulator.json`, because the emulator
cannot create entities at runtime.

To do a load, soak or failure test with the loopback setup, see
[docs/testing/load-test.md](testing/load-test.md).

## 9. RabbitMQ and IBM MQ with TLS (optional)

The profile `tls` starts a RabbitMQ broker that accepts only AMQPS with a client certificate
(mutual TLS, port 5671) and a queue manager `QM3` whose channel `DEV.APP.SVRCONN` requires TLS
(port 1415). Their certificates come from a local test CA that a script creates in
`dev/tls/certs` (ignored by git). Create the certificates first, then start the brokers:

```sh
dev/tls/generate-certs.sh
docker compose --profile tls up -d --wait
```

`config/dev-tls.yml` has a RabbitMQ connection and an IBM MQ connection named `secure` with TLS
and two routes between them: `DEV.QUEUE.1` on QM3 to `tls.out`, and `tls.in` to `DEV.QUEUE.2` on
QM3. Start the bridge from the repository root, because the certificate paths in the file are
relative to it, and with the base stack running for PostgreSQL and the default connections:

```sh
export OMB_RABBITMQ_SECURE_PASSWORD=omb-secret OMB_IBMMQ_SECURE_PASSWORD=omb-secret
java -jar target/omb-*.jar --spring.config.additional-location=\
file:config/dev-tls.yml,file:config/dev-local.yml
```

The overview shows `rabbitmq:secure` and `ibmmq:secure` as UP. Send a message through each route:

```sh
docker compose exec ibmmq-tls bash -c "echo 'hello over TLS' | /opt/mqm/samp/bin/amqsput DEV.QUEUE.1 QM3"
curl -u omb:omb-secret -H 'content-type: application/json' -X POST \
  http://localhost:15673/api/exchanges/%2F/amq.default/publish \
  -d '{"properties":{},"routing_key":"tls.in","payload":"hello over TLS","payload_encoding":"string"}'
```

The first message shows up in `tls.out` in the management UI of the TLS broker
(http://localhost:15673, `omb` / `omb-secret`), the second one in `DEV.QUEUE.2` of QM3 (web
console https://localhost:9444/ibmmq/console). The certificate expiry metric lists the three
loaded certificates:

```sh
curl -s http://localhost:8081/actuator/prometheus | grep omb_tls
```

The script also writes the client certificate as PKCS12 file `dev/tls/certs/client.p12` (password
`omb-dev-store`) to try `keystore` instead of `certificate` and `private-key`. To try the default
connections over TLS instead, point `RABBITMQ_PORT`, `IBMMQ_QMGR` and `IBMMQ_CONN_NAME` to the TLS
brokers and set `omb.rabbitmq.tls` and `omb.ibmmq.tls` (README, *TLS for RabbitMQ and IBM MQ*).
To edit the TLS settings in the web UI, start the bridge in database mode with this file as seed
(`--omb.config.source=database --omb.config.seed-file=file:config/dev-tls.yml`) and open
*Configuration* as `ada`: the connection forms have a TLS section, and *Test connections* explains
TLS failures, for example a connection with `port: 5672` says that the server does not answer with
TLS on this port.
`dev/tls/generate-certs.sh --force` replaces the certificates; recreate the TLS brokers afterwards
with `docker compose --profile tls up -d --force-recreate`.

## 10. Stop and reset

Stop the bridge with Ctrl+C. Then either stop the containers and keep their data, or remove the
containers and their data:

```sh
docker compose --profile keycloak --profile servicebus --profile tls stop
```

```sh
docker compose --profile keycloak --profile servicebus --profile tls down
```

The data lives in the containers: route state (a route stopped in the web UI stays stopped across
restarts), dead letters, the audit log and the configuration versions survive `stop` but not
`down`.

## 11. Troubleshooting

| Problem | Cause and fix |
|---|---|
| Bridge does not start, log says it cannot reach `http://localhost:8180/realms/omb` | Keycloak is not running or not ready yet. Start the profile `keycloak` and wait, or leave out `config/dev-oidc.yml`. |
| `Port is already in use` / `address already in use` | Another program uses one of the ports in section 1. Stop it, or stop an older bridge (`lsof -i :8080 -i :8081`). |
| A route shows *Stopped* right after the start | It was stopped in the web UI earlier; the state is kept in PostgreSQL. Start it again in the overview, or reset with `docker compose down`. |
| Messages stay in `omb.in`, the route counts *Failed* | The target is missing or down: check the connections at the top of the overview and the bridge log. Messages are retried; with a dead-letter endpoint they end there after the last retry. |
| Queues `omb.in` and so on are missing in RabbitMQ | The RabbitMQ container was created before the definitions existed. Recreate it: `docker compose up -d --force-recreate rabbitmq`. |
| On a Mac with Apple silicon: `no matching manifest for linux/arm64` for IBM MQ, or IBM MQ or SQL Server keep restarting | Use the current `docker-compose.yml` (it sets `platform: linux/amd64`) and turn on Rosetta emulation in Docker Desktop (section 1). |
| `unknown option: #`, or `command not found` for a word after a command | zsh (default on macOS) does not treat `#` as a comment on the command line and passes it on. Paste the commands of this guide as they are (they carry no comments), or run `setopt interactivecomments`. |
| `dev/loopback-setup.sh` stops with `bad array subscript` or `declare: -A: invalid option` | An older version of the script needed bash 4; the current one runs with the bash 3.2 of macOS. |
| TLS brokers do not start, or the bridge reports `cannot read dev/tls/certs/...` | The certificates are missing: run `dev/tls/generate-certs.sh` before `docker compose --profile tls up -d`. If Docker already created empty folders, run the script and then `docker compose --profile tls up -d --force-recreate`. |
| `PKIX path building failed` / `unable to find valid certification path` | The server certificate is not signed by the CA in `ca` or `truststore`. With the local brokers: the certificates were replaced (`--force`) but the brokers still use the old ones; recreate them. |
| `No subject alternative names matching` / `No name matching ... found` | The host name in the connection differs from the names in the server certificate. Use the name of the certificate, or set `verify-hostname: false` (testing only). |
| IBM MQ reason `2393` or `2397` | The `cipher-suite` does not match the channel's CipherSpec, or the queue manager does not trust the client certificate. The error log of the queue manager names the cause. |
| `toomanyrequests` while pulling images | Docker Hub rate limit. Log in with `docker login`, or wait and retry. |
| `mvn verify` fails in integration tests with Docker errors | Docker is not running, or Testcontainers cannot reach it; check `docker ps`. |
| `mvn verify`: `Could not find a valid Docker environment` while `docker ps` works | Testcontainers does not find the socket of the current Docker context. Export `DOCKER_HOST` as shown in section 2, or allow the default Docker socket in Docker Desktop. |
| Logged in as `nora`, page shows 403 | Expected: `nora` has no bridge role. |

## Further reading

- [README](../README.md): route configuration, dead letters, web UI, configuration in the database,
  Kubernetes and Helm.
- [docs/testing/test-catalog.md](testing/test-catalog.md): every test and live check.
- [docs/testing/load-test.md](testing/load-test.md): load, soak and failure test of all routes.
- [docs/adr](adr): architecture decisions.
