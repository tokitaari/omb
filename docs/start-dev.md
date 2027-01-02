# Starting Open Message Bridge for development

This guide tells you how to go from a new clone to a running bridge. At the end, you can log in
to the web UI, send test messages and run the tests.

WARNING: This guide is for local development only. Do not use the users, passwords and
connection strings of this guide on other systems.

The [README](../README.md#quick-start) has a short version of these steps. This guide gives more
data about each step, the variants and what to do when a step does not work.

## 1. Prerequisites

| Tool | Version | Check |
|---|---|---|
| Java (JDK) | 21 | `java -version` |
| Maven | 3.9 or newer | `mvn -version` |
| Docker with Compose | Compose v2 (`docker compose`, not `docker-compose`) | `docker compose version` |

The containers need this memory:

| Containers | Memory |
|---|---|
| Base stack (PostgreSQL, RabbitMQ, IBM MQ, Samba) | approximately 2 GB |
| Keycloak | approximately 1 GB more |
| Azure Service Bus emulator | approximately 2 GB more |
| TLS brokers | approximately 2 GB more |

To start all containers at the same time, give Docker Desktop a minimum of 6 GB.

The stack uses these ports on `localhost`. Stop other programs that use these ports.

| Port | Service |
|---|---|
| 8080 | the bridge (web UI, API) |
| 8081 | the bridge (health probes, Prometheus metrics) |
| 5432 | PostgreSQL |
| 5672, 15672 | RabbitMQ (AMQP, management UI) |
| 1414, 9443 | IBM MQ (listener, web console) |
| 1445 | Samba (SMB) |
| 2222 | SFTP (profile `sftp`) |
| 8180 | Keycloak (profile `keycloak`) |
| 5673 | Azure Service Bus emulator (profile `servicebus`) |
| 5671, 15673 | RabbitMQ with TLS (profile `tls`; AMQPS, management UI) |
| 1415, 9444 | IBM MQ with TLS, queue manager `QM3` (profile `tls`; listener, web console) |

Docker pulls the IBM MQ image from `icr.io`, Keycloak from `mirror.gcr.io` and the Service Bus
emulator from `mcr.microsoft.com`. If you use a company proxy, it must allow these registries.

**Mac with Apple silicon (M1 and later):** IBM MQ and SQL Server (for the Service Bus emulator)
have no arm64 image. Thus `docker-compose.yml` runs them as `linux/amd64`. In Docker Desktop,
turn on *Settings > General > Use Rosetta for x86_64/amd64 emulation on Apple Silicon*. If you
do not turn it on, these containers start slowly or do not start. The scripts in `dev/` run with
the bash 3.2 that macOS has.

## 2. Build and test

1. Clone the repository and run all tests:

```sh
git clone https://github.com/tokitaari/omb.git
cd omb
mvn verify
```

`mvn verify` runs all unit tests and integration tests (`*IT`). The integration tests start their
own containers with Testcontainers. Thus Docker must run, but the integration tests do not need
`docker compose`.

A full run takes 10 to 15 minutes. The first run takes longer, because Docker pulls the images.

If the integration tests fail with the error `Could not find a valid Docker environment`, do the
steps that follow. This error can occur on a Mac, when `docker` uses a socket of its own context.
Testcontainers does not look for that socket.

2. In the same terminal, tell Testcontainers to use the Docker of `docker`:

```sh
export DOCKER_HOST=$(docker context inspect --format '{{.Endpoints.docker.Host}}')
```

3. Run `mvn verify` again.

As an alternative to step 2, let Docker Desktop supply the default socket: *Settings > Advanced >
Allow the default Docker socket to be used*.

You can also run fewer tests. These commands are faster, from top to bottom:

1. Build only `target/omb-*.jar`.
2. Run only the unit tests (no Docker).
3. Run one unit test class.
4. Run one integration test class.

```sh
mvn package -DskipTests
mvn test
mvn test -Dtest=ConfigCodecTest
mvn verify -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false -Dit.test=WebUiIT
```

The [test catalog](testing/test-catalog.md) tells what each test proves.

The name of the jar has the version in `pom.xml`. After that version changes, run `mvn clean`
one time. Then `target/omb-*.jar` finds only the new jar.

## 3. Start the local infrastructure

1. Start the containers:

```sh
docker compose --profile keycloak up -d
docker compose ps
```

2. Wait until PostgreSQL, RabbitMQ, IBM MQ and Samba show `healthy` and Keycloak shows `Up`.
   IBM MQ needs up to one minute. Keycloak needs approximately 30 seconds more.
3. Make sure that Keycloak is ready: http://localhost:8180/realms/omb must answer.

Profiles add optional services:

| Command | Services |
|---|---|
| `docker compose up -d` | PostgreSQL, RabbitMQ, IBM MQ, Samba |
| `docker compose --profile keycloak up -d` | the services above and Keycloak |
| `docker compose --profile keycloak --profile servicebus up -d` | the services above and the Service Bus emulator |
| `docker compose --profile sftp up -d` | the services of the base stack and an SFTP server |
| `docker compose --profile tls up -d` | RabbitMQ and IBM MQ with TLS (section 9; make the certificates first) |

Addresses and logins of the services:

| Service | Address | Login |
|---|---|---|
| RabbitMQ management UI | http://localhost:15672 | `omb` / `omb-secret` |
| IBM MQ web console | https://localhost:9443/ibmmq/console (self-signed certificate) | `admin` / `omb-admin` |
| IBM MQ for applications | `localhost(1414)`, queue manager `QM1`, channel `DEV.APP.SVRCONN` | `app` / `omb-secret` |
| SMB share | `//localhost:1445/Shared` | `omb` / `omb-secret` |
| SFTP server (profile `sftp`) | `localhost:2222`, folders `outbox` and `archive` | `omb` / `omb-secret` |
| PostgreSQL | `localhost:5432`, database `omb` | `omb` / `omb-secret` |
| Keycloak admin console | http://localhost:8180 | `admin` / `admin` |
| Azure Service Bus emulator (profile `servicebus`) | `localhost:5673` | connection string in section 7 |

```mermaid
flowchart TB
    bridge["Bridge<br/>java -jar or mvn spring-boot:run<br/>ports 8080, 8081"]
    subgraph compose["docker compose"]
        pg[("PostgreSQL<br/>5432")]
        rmq["RabbitMQ<br/>5672, UI 15672"]
        mq["IBM MQ QM1<br/>1414, console 9443"]
        smb["Samba<br/>1445"]
        kc["Keycloak<br/>8180 (profile keycloak)"]
        sb["Service Bus emulator<br/>5673 (profile servicebus)"]
        tls["RabbitMQ 5671 and IBM MQ 1415<br/>with TLS (profile tls)"]
    end
    bridge --> pg & rmq & mq & smb
    bridge -.-> kc & sb & tls
```

When RabbitMQ starts, it makes the user `omb` and the queues `omb.in`, `omb.out`, `omb.files`
and `omb.to.files` (`dev/rabbitmq/definitions.json`). IBM MQ has the queues `DEV.QUEUE.1`,
`DEV.QUEUE.2`, `DEV.QUEUE.3` and `DEV.DEAD.LETTER.QUEUE`.

The RabbitMQ management UI shows the queues. After `dev/loopback-setup.sh`, it also shows the
queues of the loopback setup:

![RabbitMQ management UI with the queues](images/dev-rabbitmq-queues.png)

The IBM MQ web console shows the queue manager `QM1`. In this example, `ibm_dlq_to_DPCU1` has
three dead letters, and the bridge is connected:

![IBM MQ web console with the queue manager QM1](images/dev-ibmmq-queues.png)

## 4. Start the bridge

1. Build the jar and start the bridge:

```sh
mvn package -DskipTests
java -jar target/omb-*.jar --spring.config.additional-location=\
file:config/example-routes.yml,file:config/dev-local.yml,file:config/dev-oidc.yml
```

2. Make sure that `curl http://localhost:8081/actuator/health` shows `"status":"UP"`.

The configuration files contain these settings:

| File | Content |
|---|---|
| [config/example-routes.yml](../config/example-routes.yml) | four example routes between IBM MQ, RabbitMQ and the SMB share |
| [config/dev-local.yml](../config/dev-local.yml) | the local web UI users |
| [config/dev-oidc.yml](../config/dev-oidc.yml) | login with the Keycloak of the profile `keycloak` |
| [config/example-smb-only.yml](../config/example-smb-only.yml) | a bridge with only the SMB share. RabbitMQ and IBM MQ are off, thus `docker compose up -d --wait postgres samba` is sufficient |
| [config/example-sftp.yml](../config/example-sftp.yml) | a bridge with only an SFTP server (profile `sftp`) |

To use the SFTP example, start the server and give its host key to the bridge:

```sh
docker compose --profile sftp up -d --wait postgres sftp
export OMB_SFTP_LOCAL_HOST_KEY="$(docker compose exec -T sftp cat /etc/ssh/ssh_host_ed25519_key.pub)"
java -jar target/omb-*.jar \
  --spring.config.additional-location=file:config/example-sftp.yml,file:config/dev-local.yml
```

You can start the bridge without Keycloak:

1. Start the containers with `docker compose up -d`.
2. Remove `file:config/dev-oidc.yml` from the start command.

NOTE: The bridge reads the Keycloak configuration when it starts. If Keycloak does not run, the
bridge does not start.

To start the bridge from the IDE, run `io.github.tokitaari.omb.OmbApplication`. Give the same
`--spring.config.additional-location=...` as program argument.

To start the bridge with Maven, use this command:

```sh
SPRING_CONFIG_ADDITIONALLOCATION=file:config/example-routes.yml,file:config/dev-local.yml,file:config/dev-oidc.yml \
  mvn spring-boot:run
```

Do not use `-Dspring-boot.run.arguments` for this list. It divides the list at the commas.

## 5. Log in to the web UI

Open http://localhost:8080. The password of each user is `<name>-pass`.

| User | How | Role | Can |
|---|---|---|---|
| `ada` | local form | admin | all tasks, also the configuration editor and the audit log |
| `otto` | local form | operator | stop and start routes, resend and delete dead letters |
| `vera` | local form | viewer | read the overview |
| `kim` | "Log in with Keycloak" | admin | the same as `ada` |
| `kate` | "Log in with Keycloak" | operator | the same as `otto` |
| `vic` | "Log in with Keycloak" | viewer | the same as `vera` |
| `nora` | "Log in with Keycloak" | none | Keycloak accepts this user. The bridge refuses the user with 403 |
| `gus` | "Log in with Keycloak" | operator | the same as `otto`, through the Keycloak group `/IT/omb-operators` instead of a role |
| `pat` | "Log in with Keycloak" | none | only in `/Partners/omb-operators`, which is not the configured group. The bridge refuses the user with 403 |

When you log out of the bridge, the Keycloak session continues. Thus the next "Log in with
Keycloak" logs in the same user again. To change to a different Keycloak user, do one of these
steps:

- Use a private browser window.
- Sign out at http://localhost:8180/realms/omb/account first.

## 6. Send test messages

### RabbitMQ to IBM MQ

The route `rabbit-to-mq` reads from `omb.in`.

1. Publish a message to `omb.in`. Use the RabbitMQ management UI (*Queues and Streams* >
   `omb.in` > *Publish message*) or this command:

```sh
curl -u omb:omb-secret -H 'content-type: application/json' \
  -X POST http://localhost:15672/api/exchanges/%2F/amq.default/publish \
  -d '{"properties":{},"routing_key":"omb.in","payload":"hello","payload_encoding":"string"}'
```

2. Read the message from IBM MQ `DEV.QUEUE.2`. Use the web console or the sample program in
   the container:

```sh
docker compose exec ibmmq /opt/mqm/samp/bin/amqsget DEV.QUEUE.2 QM1
```

### IBM MQ to RabbitMQ

The route `mq-to-rabbit` reads from `DEV.QUEUE.1`. It changes the text to upper case. It drops
messages with the body `skip`.

1. Put a message on `DEV.QUEUE.1`:

```sh
echo hello | docker compose exec -T ibmmq /opt/mqm/samp/bin/amqsput DEV.QUEUE.1 QM1
```

2. In the RabbitMQ management UI, open `omb.out` and click *Get messages*.

### SMB to RabbitMQ

The route `files-to-rabbit` reads files from the folder `outbox`. The bridge makes `outbox` when
the route starts.

1. Upload a file into `outbox`:

```sh
echo hello > /tmp/hello.txt
docker compose cp /tmp/hello.txt samba:/tmp/hello.txt
docker compose exec samba smbclient //localhost/Shared -U omb%omb-secret -c 'cd outbox; put /tmp/hello.txt hello.txt'
```

2. Make sure that the message is in `omb.files`. The bridge moves the file to
   `outbox/.done/<date of today>/<hour>`.

`smbclient` shows the warning `Can't load /etc/samba/smb.conf`. You can ignore this warning.

NOTE: Upload the file through SMB, as shown. If you copy a file directly into the file system of
the container, SMB does not show the file until the next SMB write.

### RabbitMQ to SMB

The route `rabbit-to-files` reads from `omb.to.files`.

1. Publish a message to `omb.to.files`, as in the first example.
2. Make sure that a file `delivery-<timestamp>.txt` is in `inbox` (`smbclient ... -c 'ls inbox/*'`).

The overview at http://localhost:8080 shows the number of delivered and failed messages for each
route.

### Named RabbitMQ and IBM MQ connections

The local stack has one RabbitMQ broker and one queue manager. They are the connections with the
name `default`. To try a named connection, do these steps:

1. Make your own route file `routes.local.yml` (section 7 tells why you need your own file).
2. In this file, add a named connection that goes to the same local broker or queue manager.
   Add a route that uses it:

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

3. Before you start the bridge, set the two variables to `omb-secret`:

```sh
export OMB_RABBITMQ_LOCAL2_PASSWORD=omb-secret OMB_IBMMQ_QM1_AGAIN_PASSWORD=omb-secret
```

4. Start the bridge with `routes.local.yml`.

The overview shows the named connections under *Connections* (`rabbitmq:local2`,
`ibmmq:qm1-again`). The routes show them in their endpoints, for example
`ibmmq:qm1-again:DEV.QUEUE.3`.

## 7. Azure Service Bus emulator (optional)

The emulator needs approximately 2 GB more memory. It has these entities, from
[dev/servicebus-emulator.json](../dev/servicebus-emulator.json): the queues `omb.in`, `omb.out`,
`omb.sessions`, `omb.dlq`, `omb.dlq.events` and the topic `omb.events` with the subscription
`omb`. The emulator cannot make entities while it runs.

The bridge does not merge route lists from different configuration files. The `omb.routes` of the
last file replace all routes of the files before it. Thus you must copy the example routes into
your own file. Git ignores `*.local.yml` files.

1. Start the emulator:

```sh
docker compose --profile keycloak --profile servicebus up -d
```

2. Wait until `docker compose logs servicebus` shows `Emulator Service is Successfully Up!`.
   The emulator starts after its SQL Server. It can restart one time when SQL Server is not ready.
3. Copy the example routes:

```sh
cp config/example-routes.yml routes.local.yml
```

4. In `routes.local.yml`, add the emulator connection under `omb:` (next to `smb:`). Add the
   route at the end of `routes:`:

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

5. Start the bridge with `routes.local.yml` instead of `config/example-routes.yml`, and with the
   connection string of the emulator:

```sh
export OMB_SB_CONNECTION='Endpoint=sb://localhost:5673;SharedAccessKeyName=RootManageSharedAccessKey;SharedAccessKey=SAS_KEY_VALUE;UseDevelopmentEmulator=true;'
java -jar target/omb-*.jar --spring.config.additional-location=\
file:routes.local.yml,file:config/dev-local.yml,file:config/dev-oidc.yml
```

6. Make sure that the overview shows five routes.
7. Send a test message to the emulator queue `omb.in`. For example, use the Azure SDK for Python
   (`pip install azure-servicebus`):

```sh
python3 -c "
import os
from azure.servicebus import ServiceBusClient, ServiceBusMessage
with ServiceBusClient.from_connection_string(os.environ['OMB_SB_CONNECTION']) as client, \\
        client.get_queue_sender('omb.in') as sender:
    sender.send_messages(ServiceBusMessage('hello from Service Bus'))
"
```

8. Make sure that the message is in the RabbitMQ queue `omb.out`.

The emulator has these limits: a maximum of 1 hour time-to-live and 5 minutes duplicate
detection.

## 8. DPCU loopback test setup (optional)

`dev/loopback-setup.sh` makes a test setup. Each message in one SMB share comes back into a
different share. Each pair of shares uses a different messaging system:

| Pair | Out | Through | Back |
|---|---|---|---|
| DPCU1 | share `smb_to_DPCU1` | IBM MQ local queue `ibm_to_DPCU1`, read through its alias queue `ibm_from_DPCU1` | share `smb_from_DPCU1` |
| DPCU2 | share `smb_to_DPCU2` | RabbitMQ fanout exchange `rabbit_to_DPCU2`, bound to the queue `rabbit_from_DPCU2` | share `smb_from_DPCU2` |
| DPCU3 | share `smb_to_DPCU3` | Service Bus topic `asb_to_DPCU3`, read through its subscription `asb_from_DPCU3` | share `smb_from_DPCU3` |

RabbitMQ and Service Bus have no queue aliases. Thus an exchange and a topic are used in their
place. The six routes are in [config/loopback-test.yml](../config/loopback-test.yml).

After 3 failed redeliveries, a message goes to a dead-letter queue on the messaging system of its
pair:

- Pairs DPCU1 and DPCU3 have one dead-letter queue for each route (`ibm_dlq_to_DPCU1`,
  `ibm_dlq_from_DPCU1`, `asb_dlq_to_DPCU3`, `asb_dlq_from_DPCU3`).
- The two routes of DPCU2 share `rabbit_dlq_DPCU2`. The dead-letter page of each DPCU2 route
  shows only the dead letters of that route.

Thus the setup tests both types of dead-letter queue.

1. Start the stack. With `--wait`, the command stops when IBM MQ, RabbitMQ, Samba and PostgreSQL
   are healthy:

```sh
docker compose --profile servicebus up -d --wait
```

2. Make the shares, queues, alias and exchange. The script shows the next steps:

```sh
dev/loopback-setup.sh
```

3. Wait until `docker compose logs servicebus` shows `Emulator Service is Successfully Up!`.
4. Start the bridge with the loopback routes:

```sh
export OMB_LOOPBACK_SMB_PASSWORD='omb-secret'
export OMB_LOOPBACK_SB_CONNECTION='Endpoint=sb://localhost:5673;SharedAccessKeyName=RootManageSharedAccessKey;SharedAccessKey=SAS_KEY_VALUE;UseDevelopmentEmulator=true;'
SPRING_CONFIG_ADDITIONALLOCATION=file:config/loopback-test.yml,file:config/dev-local.yml \
  java -jar target/omb-*.jar
```

5. In a second terminal, send one file for each pair. The script shows PASS or FAIL:

```sh
dev/loopback-setup.sh --verify
```

You can start the script as shown or with `bash dev/loopback-setup.sh`, also from zsh (the
default shell on macOS). `zsh dev/loopback-setup.sh` and `sh dev/loopback-setup.sh` start the
script again with bash.

`--verify` puts a file into each `smb_to_DPCUn` share. Then it waits until a file with the same
content is in `smb_from_DPCUn`. It waits a maximum of 90 seconds (`VERIFY_TIMEOUT`). If a file
does not arrive, the script stops with exit code 1. The file name changes on the way
(`<timestamp>-<id>.msg`), because IBM MQ messages in MQSTR format do not contain the original
name.

Other options:

- `--dry-run` shows what the script does. It does not need running containers.
- `--api http://localhost:8080` loads `config/loopback-test.yml` into a bridge that keeps its
  configuration in the database (`--omb.config.source=database`). The file becomes a new version
  that replaces all routes. The bridge needs the two `OMB_LOOPBACK_*` variables in its
  environment. The script gets the user and password from `OMB_API_USER` and `OMB_API_PASSWORD`
  (default `ada` / `ada-pass`).

You can run the script many times with the same result. The Samba shares exist only while the
samba container exists. The IBM MQ and RabbitMQ objects exist only until `docker compose down`.
Thus run the script again after Docker made the containers again. The Service Bus entities come
from `dev/servicebus-emulator.json`, because the emulator cannot make entities while it runs.

For a load, soak or failure test with the loopback setup, refer to
[docs/testing/load-test.md](testing/load-test.md).

## 9. RabbitMQ and IBM MQ with TLS (optional)

The profile `tls` starts two brokers:

- A RabbitMQ broker that accepts only AMQPS with a client certificate (mutual TLS, port 5671).
- A queue manager `QM3`. Its channel `DEV.APP.SVRCONN` requires TLS (port 1415).

A script makes their certificates from a local test CA in `dev/tls/certs`. Git ignores this
folder.

1. Make the certificates and start the brokers:

```sh
dev/tls/generate-certs.sh
docker compose --profile tls up -d --wait
```

`config/dev-tls.yml` has a RabbitMQ connection and an IBM MQ connection with the name `secure`.
Both use TLS. The file also has two routes between them: `DEV.QUEUE.1` on QM3 to `tls.out`, and
`tls.in` to `DEV.QUEUE.2` on QM3.

2. Make sure that the base stack runs. The bridge needs it for PostgreSQL and the default
   connections.
3. Start the bridge from the root folder of the repository. The certificate paths in the file
   are relative to this folder.

```sh
export OMB_RABBITMQ_SECURE_PASSWORD=omb-secret OMB_IBMMQ_SECURE_PASSWORD=omb-secret
java -jar target/omb-*.jar --spring.config.additional-location=\
file:config/dev-tls.yml,file:config/dev-local.yml
```

4. Make sure that the overview shows `rabbitmq:secure` and `ibmmq:secure` as UP.
5. Send a message through each route:

```sh
docker compose exec ibmmq-tls bash -c "echo 'hello over TLS' | /opt/mqm/samp/bin/amqsput DEV.QUEUE.1 QM3"
curl -u omb:omb-secret -H 'content-type: application/json' -X POST \
  http://localhost:15673/api/exchanges/%2F/amq.default/publish \
  -d '{"properties":{},"routing_key":"tls.in","payload":"hello over TLS","payload_encoding":"string"}'
```

6. Make sure that the messages arrived:
   - The first message is in `tls.out` in the management UI of the TLS broker
     (http://localhost:15673, `omb` / `omb-secret`).
   - The second message is in `DEV.QUEUE.2` of QM3 (web console
     https://localhost:9444/ibmmq/console).
7. Make sure that the certificate expiry metric shows the three loaded certificates:

```sh
curl -s http://localhost:8081/actuator/prometheus | grep omb_tls
```

More tests with TLS:

- The script also writes the client certificate as PKCS12 file `dev/tls/certs/client.p12`
  (password `omb-dev-store`). Use it to try `keystore` instead of `certificate` and
  `private-key`.
- To try the default connections with TLS, set `RABBITMQ_PORT`, `IBMMQ_QMGR` and
  `IBMMQ_CONN_NAME` to the TLS brokers. Then set `omb.rabbitmq.tls` and `omb.ibmmq.tls`
  (refer to the [configuration reference](configuration-reference.md#tls-for-rabbitmq-and-ibm-mq)).
- To edit the TLS settings in the web UI, start the bridge in database mode with this file as
  seed (`--omb.config.source=database --omb.config.seed-file=file:config/dev-tls.yml`). Then open
  *Configuration* as `ada`. The connection forms have a TLS section. *Test connections* tells
  the cause of TLS failures. For example, for a connection with `port: 5672`, it tells that the
  server does not answer with TLS on this port.
- `dev/tls/generate-certs.sh --force` replaces the certificates. After this, make the TLS brokers
  again with `docker compose --profile tls up -d --force-recreate`.

## 10. Stop and reset

1. Stop the bridge with Ctrl+C.
2. Do one of these steps:
   - To stop the containers and keep their data:

```sh
docker compose --profile keycloak --profile servicebus --profile tls stop
```

   - To remove the containers and their data:

```sh
docker compose --profile keycloak --profile servicebus --profile tls down
```

The data is in the containers. This data stays after `stop`, but not after `down`:

- Route state. A route that you stop in the web UI stays stopped after a restart.
- Dead letters.
- The audit log.
- The configuration versions.

## 11. Troubleshooting

| Problem | Cause and correction |
|---|---|
| The bridge does not start. The log tells that it cannot connect to `http://localhost:8180/realms/omb` | Keycloak does not run or is not ready. Start the profile `keycloak` and wait, or remove `config/dev-oidc.yml` from the start command. |
| `Port is already in use` / `address already in use` | A different program uses one of the ports in section 1. Stop that program, or stop an older bridge (`lsof -i :8080 -i :8081`). |
| A route shows *Stopped* immediately after the start | A user stopped the route in the web UI before. PostgreSQL keeps the state. Start the route again in the overview, or reset with `docker compose down`. |
| Messages stay in `omb.in`, and the route shows *Failed* | The target is missing or does not run. Look at the connections at the top of the overview and at the log of the bridge. The bridge tries the messages again. If the route has a dead-letter endpoint, the messages go there after the last retry. |
| The queues `omb.in` and the other queues are not in RabbitMQ | Docker made the RabbitMQ container before the definitions existed. Make the container again: `docker compose up -d --force-recreate rabbitmq`. |
| On a Mac with Apple silicon: `no matching manifest for linux/arm64` for IBM MQ, or IBM MQ or SQL Server restart again and again | Use the current `docker-compose.yml` (it sets `platform: linux/amd64`). Turn on Rosetta emulation in Docker Desktop (section 1). |
| `unknown option: #`, or `command not found` for a word after a command | zsh (default on macOS) does not read `#` as a comment on the command line. It gives the text to the command. Paste the commands of this guide as they are (they have no comments), or run `setopt interactivecomments`. |
| `dev/loopback-setup.sh` stops with `bad array subscript` or `declare: -A: invalid option` | An older version of the script needed bash 4. The current version runs with the bash 3.2 of macOS. Get the current version. |
| The TLS brokers do not start, or the bridge shows `cannot read dev/tls/certs/...` | The certificates are missing. Run `dev/tls/generate-certs.sh` before `docker compose --profile tls up -d`. If Docker made empty folders, run the script and then `docker compose --profile tls up -d --force-recreate`. |
| `PKIX path building failed` / `unable to find valid certification path` | The CA in `ca` or `truststore` did not sign the server certificate. With the local brokers: you replaced the certificates (`--force`), but the brokers use the old certificates. Make the brokers again. |
| `No subject alternative names matching` / `No name matching ... found` | The host name in the connection is not one of the names in the server certificate. Use a name of the certificate, or set `verify-hostname: false` (only for tests). |
| IBM MQ reason `2393` or `2397` | The `cipher-suite` is not correct for the CipherSpec of the channel, or the queue manager does not trust the client certificate. The error log of the queue manager tells the cause. |
| `toomanyrequests` when Docker pulls images | Docker Hub limits the number of pulls. Log in with `docker login`, or wait and try again. |
| `mvn verify` fails in integration tests with Docker errors | Docker does not run, or Testcontainers cannot connect to it. Examine the output of `docker ps`. |
| `mvn verify`: `Could not find a valid Docker environment`, but `docker ps` works | Testcontainers does not find the socket of the current Docker context. Export `DOCKER_HOST` as shown in section 2, or allow the default Docker socket in Docker Desktop. |
| Logged in as `nora`, the page shows 403 | This is correct: `nora` has no bridge role. |

## More documents

- [README](../README.md): overview and list of all guides.
- [Configuration reference](configuration-reference.md): all configuration keys.
- [Test catalog](testing/test-catalog.md): all tests and live checks.
- [Load test](testing/load-test.md): load, soak and failure test of all routes.
- [Test lab installer](testing/testlab.md): install, update, clean and remove a test scenario with one command.
- [Test lab in VMware](testing/testlab-vmware.md): make the bridge VM and the broker VM in VMware Fusion, Workstation or ESXi.
- [Architecture decisions](adr): the decision records.
