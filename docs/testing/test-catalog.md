# Test catalog

Every automated test, what it proves and how it is set up, for review.
Run all tests with `mvn verify` (Docker must be running; containers start automatically).

## Test infrastructure

`src/test/java/io/github/tokitaari/omb/support/TestInfrastructure.java` starts these
containers once per test JVM, with the same images and versions as `docker-compose.yml`:

| Container | Image | Settings used by tests |
|---|---|---|
| RabbitMQ | `rabbitmq:4.4.1-management` | default Testcontainers admin user |
| IBM MQ | `icr.io/ibm-messaging/mq:10.0.1.0-r2` | QM `QM1`, channel `DEV.APP.SVRCONN`, user `app` |
| Samba | `dockurr/samba:4.23.10` | share `Shared`, user `omb` |

At start-up it also defines the IBM MQ queues `DEV.OMB.IN`, `DEV.OMB.OUT`, `DEV.OMB.LATE`,
`DEV.OMB.POISON` and `DEV.OMB.DLQ` with `runmqsc` (the developer image authorises user `app` for `DEV.**`).

Bridge tests observe the bridge only from the outside: `support/BrokerClient.java` puts and
gets messages with its own IBM MQ JMS and RabbitMQ connections, independent of the code under test.
Each bridge test class gets its own Spring context with one route (`@DirtiesContext`), so routes
of different classes never compete for the same queue.

Connection details are injected into the Spring context with `@DynamicPropertySource`.
No mocks are used: every test talks to a real broker or share.

## Tests

### T-01 IBM MQ round trip
- Class: `IbmMqRoundTripIT.messageSentToIbmMqCanBeReceivedAgain`
- Proves: the `ibmmq` Camel component (IBM MQ Jakarta client, transacted sessions) can put and get messages.
- Steps: put a text message with a random payload to `DEV.QUEUE.1`; receive from the same queue (timeout 10 s).
- Expected: the received body equals the sent payload.

### T-02 RabbitMQ round trip
- Class: `RabbitMqRoundTripIT.messageSentToRabbitMqCanBeReceivedAgain`
- Proves: Camel `spring-rabbitmq` can publish and consume using the Spring Boot RabbitMQ connection.
- Steps: declare durable queue `omb.smoke`; publish a random payload to the default exchange with routing key `omb.smoke`; receive from the queue (timeout 10 s).
- Expected: the received body equals the sent payload.
- Note: queues are declared explicitly; the bridge does not create broker topology implicitly.

### T-03 SMB round trip
- Class: `SmbRoundTripIT.fileWrittenToShareCanBeReadAgain`
- Proves: Camel `smb` can write to and read from a Samba share with user/password authentication.
- Steps: write `message.txt` with a random payload to a fresh directory `smoke-<uuid>` on `Shared`; poll the directory with `delete=true` (timeout 10 s).
- Expected: the read content equals the written payload.

### T-04 Health endpoint
- Class: `HealthEndpointIT.healthReportsRabbitMqAndIbmMqAsUp`
- Proves: `/actuator/health` (used later by Kubernetes probes) reports both broker connections.
- Steps: start the app on a random port; GET `/actuator/health`; parse the JSON.
- Expected: `status`, `components.rabbit.status` and `components.jms.status` are `UP`; `components.jms.details.provider` contains `IBM MQ`.

### T-05 Route configuration validation (unit test)
- Class: `config.BridgeRouteValidationTest` (7 tests)
- Proves: incomplete or dangerous route definitions are rejected at start-up instead of silently losing messages.
- Cases: complete route gets defaults (retry forever, 1 s initial delay, 1 min max delay, no dead letter); missing id; missing source or target (message names the route); IBM MQ endpoint without queue; RabbitMQ endpoint without queue or routing key; finite retries without dead-letter endpoint; duplicate route ids.
- Expected: `IllegalArgumentException` with a message naming the problem; defaults as listed.

### T-06 IBM MQ → RabbitMQ: transformed and in order
- Class: `bridge.IbmMqToRabbitMqBridgeIT.forwardsAllMessagesTransformedAndInOrder`
- Route: `DEV.OMB.IN` → RabbitMQ queue `omb.out`, filter `${body} startsWith 'keep'`, transform `${body.toUpperCase()}`.
- Steps: put 50 messages `keep-0` … `keep-49` to `DEV.OMB.IN`; receive 50 from `omb.out` (timeout 30 s).
- Expected: exactly `KEEP-0` … `KEEP-49`, in that order.

### T-07 Filter drops non-matching messages
- Class: `bridge.IbmMqToRabbitMqBridgeIT.dropsMessagesRejectedByTheFilter`
- Steps: put `drop-me`, then `keep-marker`; try to receive 2 messages from `omb.out` (timeout 5 s); check the source queue.
- Expected: only `KEEP-MARKER` arrives; `DEV.OMB.IN` is empty (the dropped message was consumed, not stuck).

### T-08 Transformer
- Covered by T-06 (every body is upper-cased) and T-11 (`substring`).

### T-09 RabbitMQ → IBM MQ: unchanged and in order
- Class: `bridge.RabbitMqToIbmMqBridgeIT.forwardsAllMessagesUnchangedAndInOrder`
- Route: RabbitMQ queue `omb.in` → `DEV.OMB.OUT`, no filter or transformer.
- Steps: publish 50 messages `message-0` … `message-49` to `omb.in`; receive 50 from `DEV.OMB.OUT` (timeout 30 s).
- Expected: exactly the sent bodies in the same order; `omb.in` is empty afterwards.

### T-10 Guaranteed delivery when the target is not ready
- Class: `bridge.GuaranteedDeliveryIT.messageIsDeliveredOnceTheTargetBecomesAvailable`
- Route: `DEV.OMB.LATE` → RabbitMQ queue `omb.late`, retry delay 200 ms to 500 ms.
- Steps: make sure `omb.late` does not exist; put one message; wait 3 s; declare `omb.late`; receive (timeout 10 s).
- Expected: the message arrives exactly once.
- Why it matters: RabbitMQ accepts and silently drops messages that match no queue. The bridge publishes with `mandatory` and publisher confirms, treats a returned message as a failure and keeps the source message until it is delivered.
- Mutation check (2026-12-09): with the "returned message" check disabled in `ReliableRabbitSender`, this test fails (message lost), so the test does detect the loss.

### T-11 Poison message goes to the dead-letter queue
- Class: `bridge.DeadLetterIT.poisonMessageGoesToDeadLetterQueueAndFollowingMessagesAreDelivered`
- Route: `DEV.OMB.POISON` → RabbitMQ queue `omb.poison`, transform `${body.substring(6)}`, 2 retries from 100 ms, dead letter IBM MQ `DEV.OMB.DLQ`.
- Steps: put `bad` (transform fails), then `hello world`.
- Expected: `omb.poison` receives only `world`; `DEV.OMB.DLQ` receives `bad` unchanged (original message, not a partially processed one).

## Manual live checks (step 1)

Run against `docker compose up -d` and `java -jar target/omb-0.1.0-SNAPSHOT.jar`:

| Check | Expected | Result 2026-12-09 |
|---|---|---|
| `GET /actuator/health` | HTTP 200, rabbit and jms `UP` | Passed |
| Stop RabbitMQ container, `GET /actuator/health` | HTTP 503, rabbit `DOWN` | Passed |
| Start RabbitMQ again, wait 15 s | rabbit `UP` again | Passed |
| `smbclient` put, list, delete on `//localhost/Shared` | file listed, then removed | Passed |
| RabbitMQ UI, Connections | one running connection from user `omb` | Passed |
| IBM MQ web console | QM1 shown with its local queues | Passed |

## Manual live checks (step 2)

Run against `docker compose up -d` with `config/example-routes.yml`
(`mq-to-rabbit`: `DEV.QUEUE.1` → `omb.out`, filter `${body} != 'skip'`, upper-case;
`rabbit-to-mq`: `omb.in` → `DEV.QUEUE.2`):

| Check | Expected | Result 2026-12-09 |
|---|---|---|
| App start | 3 Camel routes started (`mq-to-rabbit`, `rabbit-to-mq`, `rabbit-to-mq-dead-letter`) | Passed |
| Put `hello from ibm mq`, `skip`, `second message` to `DEV.QUEUE.1` (MQ REST API) | `omb.out` holds `HELLO FROM IBM MQ`, `SECOND MESSAGE` in order, persistent, with header `omb-source-message-id`; `skip` dropped | Passed (screenshot 06) |
| Publish `hello from rabbitmq`, `another one` to `omb.in` (RabbitMQ HTTP API) | `DEV.QUEUE.2` depth 2, payloads intact | Passed (screenshot 07/08, `amqsbcg` browse) |

Observation: a RabbitMQ message without `content_type` arrives in IBM MQ as a JMS bytes message
with an RFH2 header (format `MQHRF2`). Non-JMS IBM MQ applications may expect plain `MQSTR`
messages; this is an open design question.

## Results

| Date | Commit | Command | Result |
|---|---|---|---|
| 2026-12-09 | eff554e | `mvn verify` | 4 run, 0 failures, 0 errors, 0 skipped |
| 2026-12-09 | step 2 branch | `mvn verify` | 7 unit + 9 integration run, 0 failures, 0 errors, 0 skipped |
