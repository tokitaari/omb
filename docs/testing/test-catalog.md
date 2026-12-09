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

## Results

| Date | Commit | Command | Result |
|---|---|---|---|
| 2026-12-09 | eff554e | `mvn verify` | 4 run, 0 failures, 0 errors, 0 skipped |
