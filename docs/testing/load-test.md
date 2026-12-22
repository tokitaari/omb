# Load, soak and failure test

This guide tells you how to do a load test of all routes of the DPCU loopback setup. The test
sends files at a constant rate with bursts. It can also kill and start containers and the bridge
while the traffic runs. At the end, it makes a report with graphs.

The test checks these conditions for each pair:

- **No loss**: each message that the test sends arrives in `smb_from_DPCUn`.
- **No duplicates**: each message arrives only one time.
- **Order**: the messages arrive in the sequence in which the test sent them.
- **No damage**: the content of each message is the same as the content that the test sent.

The test also records these values:

- The throughput.
- The latency from send to arrival.
- The backlog.
- The memory of the bridge and of the containers.
- The number of dead letters.

The test catalog has the results of the runs (T-212 to T-214, and T-217 after the fixes).

## How the test works

The loopback setup has three pairs. Each pair sends a file from an SMB share through one
messaging system to another SMB share (see `docs/start-dev.md`, section "DPCU loopback test
setup"):

| Pair | Path |
|---|---|
| DPCU1 | `smb_to_DPCU1` → IBM MQ queue `ibm_to_DPCU1` → alias `ibm_from_DPCU1` → `smb_from_DPCU1` |
| DPCU2 | `smb_to_DPCU2` → RabbitMQ exchange `rabbit_to_DPCU2` → queue `rabbit_from_DPCU2` → `smb_from_DPCU2` |
| DPCU3 | `smb_to_DPCU3` → Service Bus topic `asb_to_DPCU3` → subscription `asb_from_DPCU3` → `smb_from_DPCU3` |

`dev/loadtest/loadtest.py` does these steps:

1. It starts the bridge with the loopback routes.
2. For each pair, it writes text files into `smb_to_DPCUn` over SMB. It writes each file under a
   hidden name and then gives the file its real name. Thus the bridge never reads a file that is
   not complete.
3. The first line of each file has the run, the pair, a sequence number, the send time and a
   SHA-256 checksum of the content. The bridge can change the file name, thus the test uses this
   line to identify a message.
4. The file `dev/loadtest/compose.loadtest.yml` mounts the folder of the shares from the host.
   The test reads each new file in `smb_from_DPCUn` and then removes it.
5. Each 5 seconds, the test records metrics. Each 30 seconds, it also records the memory of the
   containers and the depth of the IBM MQ queues.
6. If you give a failure plan, the test does the steps of the plan at the given times.
7. After the traffic, the test waits until all messages arrived, or until no message arrived for
   5 minutes. Then it compares what it sent with what arrived.

```mermaid
flowchart TB
    lt["loadtest.py"] -- "1. writes files" --> to["smb_to_DPCUn"]
    to --> bridge["Bridge"]
    bridge <--> broker["IBM MQ, RabbitMQ<br/>or Service Bus"]
    bridge --> from["smb_from_DPCUn"]
    from -- "2. reads and removes" --> lt
    lt -- "3. results" --> res["summary.json,<br/>report.md, charts"]
    plan["Failure plan<br/>(optional)"] -. "kill, pause, restart" .-> broker
    plan -. "kill, stop, restart" .-> bridge
```

The messages have different sizes:

- 80 % have 200 bytes to 4 KB.
- 17 % have 4 KB to 50 KB.
- 3 % have 50 KB to 200 KB.

## Prerequisites

- Docker with Docker Compose.
- Java 21 and Maven, to build the bridge.
- Python 3.9 or later with the packages `smbprotocol`, `matplotlib` and `requests`:

```sh
python3 -m pip install smbprotocol matplotlib requests
```

## Start the test environment

1. Build the bridge:

```sh
mvn -DskipTests package
```

2. Start the containers with the load test override:

```sh
docker compose -f docker-compose.yml -f dev/loadtest/compose.loadtest.yml --profile servicebus up -d
```

3. Create the shares, queues and exchange of the loopback setup:

```sh
dev/loopback-setup.sh
```

Do not start the bridge yourself. The test starts and stops it.

The override mounts the folder `target/loadtest/loopback` as `/loopback` in the samba
container. To use a different folder, set `OMB_LOADTEST_LOOPBACK` before you start the
containers and before you start the test.

## Do a soak test

This command sends traffic for 60 minutes. The base rate is 1.16 messages per second for all
pairs together (100,000 messages a day, 10 times the expected volume). Each 15 minutes, each
pair gets a burst of 300 messages:

```sh
python3 dev/loadtest/loadtest.py --name soak --duration 60m
```

The test writes the results into `target/loadtest/soak-<date>-<time>/`. The exit code is 0 if
all messages arrived one time, complete and in order.

Important options:

| Option | Default | Meaning |
|---|---|---|
| `--duration` | `10m` | How long the test sends traffic (for example `90m` or `2h`) |
| `--rate` | `1.16` | Base rate in messages per second, for all pairs together |
| `--burst-every` | `15m` | Time between bursts; `0` means no bursts |
| `--burst-size` | `300` | Messages for each pair in one burst |
| `--failures` | none | Failure plan, see below |
| `--config` | loopback routes | `SPRING_CONFIG_ADDITIONALLOCATION` of the bridge |
| `--java-opts` | `-Xmx512m` | JVM options of the bridge |

Use `python3 dev/loadtest/loadtest.py --help` to see all options.

To find the maximum throughput, send one large burst without base traffic:

```sh
python3 dev/loadtest/loadtest.py --name capacity --duration 2m --rate 0 --burst-every 1m --burst-size 2000
```

## Do a failure test

The failure plan `dev/loadtest/failures-all.txt` kills, pauses and starts each container and the
bridge while the traffic runs. Each line has one step:

```text
<time> <action> <target> [<down time>]
```

| Action | What the test does |
|---|---|
| `kill` | It kills the container with SIGKILL. After the down time, it starts the container again. |
| `restart` | It stops the container correctly and starts it again. |
| `pause` | It stops all processes of the container for the down time. The server does not answer, as if it hangs. |
| `stop` | Only for `omb`: it stops the bridge correctly with SIGTERM. After the down time, it starts the bridge again. |

The targets are the compose services `rabbitmq`, `ibmmq`, `servicebus`, `postgres` and `samba`,
and `omb` for the bridge. After the samba container starts again, the test runs
`dev/loopback-setup.sh` again, because the samba image makes a new configuration at each start.

Use the routes with retries forever for the failure test. With the 3 retries of the loopback
routes, a broker that is down for more than about 7 seconds moves messages to the dead-letter
queues:

```sh
python3 dev/loadtest/loadtest.py --name failures --duration 47m --failures dev/loadtest/failures-all.txt \
  --config file:config/loopback-test.yml,file:dev/loadtest/routes-retry-forever.yml,file:config/dev-local.yml
```

The failure plan can also have network faults between the bridge and the brokers. For a long run
with network faults and a bridge in a VM, refer to [network-fault-test.md](network-fault-test.md).

## Do a load test of the API and the web UI

`dev/loadtest/apiload.py` sends requests to the web UI and to the configuration API while
`loadtest.py` sends traffic through the routes. It needs the bridge in database mode and the
Keycloak of the compose profile `keycloak`.

1. Start Keycloak:

```sh
docker compose -f docker-compose.yml -f dev/loadtest/compose.loadtest.yml --profile keycloak up -d keycloak
```

2. Start the traffic with the settings of `dev/loadtest/api-load.yml`:

```sh
python3 dev/loadtest/loadtest.py --name api --duration 20m \
  --config file:config/loopback-test.yml,file:config/dev-local.yml,file:dev/loadtest/api-load.yml
```

3. In a second terminal, when the first terminal shows `traffic-begin`, start the API load:

```sh
python3 dev/loadtest/apiload.py --duration 900 --out target/loadtest/api-requests
```

`apiload.py` does these steps at the same time:

- 20 web UI users log in with HTTP Basic. 12 viewers load the overview, 5 operators load the
  dead-letter pages and 3 admins load the audit log and the configuration page.
- 5 script clients get bearer tokens from Keycloak (client `omb-loadtest`, which the script
  makes). They read the configuration and its versions and validate the configuration.
- Each 60 seconds, an admin changes the redelivery of one route with `PUT /api/config`. The
  bridge then restarts that route while it carries traffic.
- After 2 minutes, IBM MQ refuses messages for `ibm_to_DPCU1` for 30 seconds. The route
  `DPCU1-smb-to-ibm` moves the messages to its dead-letter queue. Then an operator sends all
  dead letters back to the source through the web UI.

The results are in `requests.csv`, `summary-api.json` and `report-api.md`. The resent messages
arrive after newer messages. Thus `loadtest.py` shows them as out of order. This is correct: a
dead letter goes back to the end of the source.

## Read the results

Each result folder has these files:

| File | Content |
|---|---|
| `report.md` | Result table for each pair, events and graphs |
| `summary.json` | Results for each pair: lost, duplicate and out-of-order sequence numbers, latency percentiles |
| `sent.csv`, `received.csv` | Each message that the test sent and each file that arrived |
| `samples.jsonl` | Metrics of the bridge, backlogs, queue depths and container memory |
| `events.csv` | Start and stop of the traffic and of each failure step |
| `omb-<n>.log` | Log of each start of the bridge |
| `*.png` | Graphs: throughput, latency, backlog, bridge memory, container memory, dead letters |

Examples from a failure test of 47 minutes. A dashed line is a step of the failure plan:

![Throughput graph of a failure test](../images/report-failures-throughput.png)

![Latency graph of a failure test](../images/report-failures-latency.png)

To make the report again from the files, run:

```sh
python3 dev/loadtest/report.py target/loadtest/<result folder>
```

## Test the checker

The unit tests of the checker need no containers:

```sh
python3 -m unittest discover -s dev/loadtest/tests
```
