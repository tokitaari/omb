# Test catalog

This catalog lists each automated test for review: what it shows, and how it is set up. It also
lists the manual live checks and the results of each run.

To run all tests, use `mvn verify`. Docker must run. The tests start their containers
automatically.

## Test infrastructure

`src/test/java/io/github/tokitaari/omb/support/TestInfrastructure.java` starts these containers
one time for each test JVM. It uses the same images and versions as `docker-compose.yml`:

| Container | Image | Settings that the tests use |
|---|---|---|
| RabbitMQ | `rabbitmq:4.4.1-management` | default Testcontainers admin user |
| IBM MQ | `icr.io/ibm-messaging/mq:10.0.1.0-r2` | QM `QM1`, channel `DEV.APP.SVRCONN`, user `app` |
| Samba | `dockurr/samba:4.23.10` | share `Shared`, user `omb` |
| PostgreSQL | `postgres:18.7` | database `omb`, user `omb` (duplicate detection) |

At start, it also makes these IBM MQ queues with `runmqsc`: `DEV.OMB.IN`, `DEV.OMB.OUT`,
`DEV.OMB.LATE`, `DEV.OMB.POISON`, `DEV.OMB.DLQ`, `DEV.OMB.MQSTR`, `DEV.OMB.JMS` and
`DEV.OMB.DEDUP`. The developer image gives user `app` access to `DEV.**`.

Bridge tests look at the bridge only from the outside. `support/BrokerClient.java` puts and gets
messages with its own IBM MQ JMS and RabbitMQ connections, independent of the code under test.
Each bridge test class gets its own Spring context with one route (`@DirtiesContext`). Thus routes
of different classes never read from the same queue.

The test SMB share has the connection name `test` (`omb.smb.test.*`). `BrokerClient` writes,
lists and reads files on it with its own smbj client.

Tests of named RabbitMQ and IBM MQ connections also use `support/SecondBrokers.java`. It starts a
second RabbitMQ broker and a second IBM MQ queue manager `QM2` (same images). QM2 has the queues
`DEV.OMB.NC.OUT`, `DEV.OMB.NC.POISON`, `DEV.OMB.NC.DLQ` and `DEV.OMB.NC.RELOAD`. The tests can
make a `BrokerClient` for these brokers. Thus they can examine on which broker a message arrived.

Tests of the Azure Service Bus connector use `support/ServiceBusInfrastructure.java`. It starts
the official emulator `mcr.microsoft.com/azure-messaging/servicebus-emulator:latest` with SQL
Server `mcr.microsoft.com/mssql/server:2022-latest`, one time for each test JVM, and only when such
a test runs. The emulator cannot make entities while it runs. The queues, topics and subscriptions
come from `src/test/resources/servicebus/emulator-config.json`:

| Entity | Settings |
|---|---|
| `sb.in` | |
| `sb.out` | duplicate detection, 5 minutes (the maximum of the emulator) |
| `sb.lock` | 5 s lock, one delivery |
| `sb.session.in`, `sb.session.out`, `sb.session.dl` | sessions |
| `sb.dlq` | duplicate detection, two deliveries |
| `sb.dlq.topic` | two deliveries |
| `sb.dl.src` | |
| topic `sb.topic` | subscriptions `omb` and `check` |
| topic `sb.topic.dl` | subscription `omb` |

The emulator has the connection name `test` (`omb.servicebus.test.connection-string`, a reference
to the variable with the connection string of the emulator).

`@DynamicPropertySource` gives the connection details to the Spring context. The tests use no
mocks: each test uses a real broker or share.

## Tests

### T-01 IBM MQ round trip
- Class: `IbmMqRoundTripIT.messageSentToIbmMqCanBeReceivedAgain`
- Purpose: the `ibmmq` Camel component (IBM MQ Jakarta client, transacted sessions) can put and get messages.
- Steps: put a text message with a random payload to `DEV.QUEUE.1`. Receive from the same queue (timeout 10 s).
- Expected: the received body is the same as the sent payload.

### T-02 RabbitMQ round trip
- Class: `RabbitMqRoundTripIT.messageSentToRabbitMqCanBeReceivedAgain`
- Purpose: Camel `spring-rabbitmq` can publish and consume with the Spring Boot RabbitMQ connection.
- Steps: declare the durable queue `omb.smoke`. Publish a random payload to the default exchange with routing key `omb.smoke`. Receive from the queue (timeout 10 s).
- Expected: the received body is the same as the sent payload.
- Note: the test declares the queues itself. The bridge does not make broker topology.

### T-03 SMB round trip
- Class: `SmbRoundTripIT.fileWrittenToShareCanBeReadAgain`
- Purpose: Camel `smb` can write to and read from a Samba share with user/password authentication.
- Steps: write `message.txt` with a random payload to a new directory `smoke-<uuid>` on `Shared`. Poll the directory with `delete=true` (timeout 10 s).
- Expected: the read content is the same as the written payload.

### T-04 Health endpoint
- Class: `HealthEndpointIT.healthReportsRabbitMqAndIbmMqAsUp`
- Purpose: `/actuator/health` (for the Kubernetes probes) shows the two broker connections.
- Steps: start the application on a random port. GET `/actuator/health` on the management port as a local admin (HTTP Basic). Parse the JSON.
- Expected: `status`, `components.rabbit.status` and `components.jms.status` are `UP`. `components.jms.details.provider` contains `IBM MQ`.

### T-05 Route configuration validation (unit test)
- Class: `config.BridgeRouteValidationTest` (16 tests)
- Purpose: the bridge refuses incomplete or dangerous route definitions at start. It does not lose messages without a message.
- Cases:
  - A complete route gets defaults: retry always, 1 s initial delay, 1 min max delay, no dead letter.
  - Missing id. Missing source or target (the message gives the route).
  - IBM MQ endpoint without queue. RabbitMQ endpoint without queue or routing key.
  - Finite retries without dead-letter endpoint. Duplicate route ids.
  - IBM MQ endpoints use `message-format: mqstr` by default and accept `jms`. `message-format` on a RabbitMQ endpoint is refused.
  - SMB endpoint without connection or directory. SMB source uses `after-read: move` by default.
  - A route that uses an undefined SMB connection (the message gives the route and the connection).
  - SMB connection without host, share or username. Default port 445.
  - Route ids with characters other than letters, digits, `.`, `_`, `-`, or longer than 100 characters.
  - `stable-for` only on SMB sources (not on targets, dead letters or other endpoint types), and not negative.
  - `retention` only on dead-letter endpoints, and positive.
  - `done-retention` only on SMB sources with `after-read: move`, and a minimum of `1d` (T-220).
- Expected: `IllegalArgumentException` with a message that gives the problem. Defaults as listed.

### T-06 IBM MQ → RabbitMQ: transformed and in order
- Class: `bridge.IbmMqToRabbitMqBridgeIT.forwardsAllMessagesTransformedAndInOrder`
- Route: `DEV.OMB.IN` → RabbitMQ queue `omb.out`, filter `${body} startsWith 'keep'`, transform `${body.toUpperCase()}`.
- Steps: put 50 messages `keep-0` … `keep-49` to `DEV.OMB.IN`. Receive 50 from `omb.out` (timeout 30 s).
- Expected: exactly `KEEP-0` … `KEEP-49`, in that order.

### T-07 Filter drops non-matching messages
- Class: `bridge.IbmMqToRabbitMqBridgeIT.dropsMessagesRejectedByTheFilter`
- Steps: put `drop-me`, then `keep-marker`. Try to receive 2 messages from `omb.out` (timeout 5 s). Examine the source queue.
- Expected: only `KEEP-MARKER` arrives. `DEV.OMB.IN` is empty: the route read the dropped message, and the message did not stay in the queue.

### T-08 Transformer
- T-06 (each body in upper case) and T-11 (`substring`) test the transformer.

### T-09 RabbitMQ → IBM MQ: unchanged and in order
- Class: `bridge.RabbitMqToIbmMqBridgeIT.forwardsAllMessagesUnchangedAndInOrder`
- Route: RabbitMQ queue `omb.in` → `DEV.OMB.OUT`, no filter or transformer.
- Steps: publish 50 messages `message-0` … `message-49` to `omb.in`. Receive 50 from `DEV.OMB.OUT` (timeout 30 s).
- Expected: exactly the sent bodies, in the same order. After this, `omb.in` is empty.

### T-10 Guaranteed delivery when the target is not ready
- Class: `bridge.GuaranteedDeliveryIT.messageIsDeliveredOnceTheTargetBecomesAvailable`
- Route: `DEV.OMB.LATE` → RabbitMQ queue `omb.late`, retry delay 200 ms to 500 ms.
- Steps: make sure that `omb.late` does not exist. Put one message. Wait 3 s. Declare `omb.late`. Receive (timeout 10 s).
- Expected: the message arrives exactly one time.
- Why it is important: RabbitMQ accepts messages that agree with no queue, and drops them without an error. The bridge publishes with `mandatory` and publisher confirms. It handles a returned message as a failure, and keeps the source message until the delivery is done.
- Mutation check (2026-12-09): with the "returned message" check off in `ReliableRabbitSender`, this test fails (message lost). Thus the test finds the loss.

### T-11 Poison message goes to the dead-letter queue
- Class: `bridge.DeadLetterIT.poisonMessageGoesToDeadLetterQueueAndFollowingMessagesAreDelivered`
- Route: `DEV.OMB.POISON` → RabbitMQ queue `omb.poison`, transform `${body.substring(6)}`, 2 retries from 100 ms, dead letter IBM MQ `DEV.OMB.DLQ`.
- Steps: put `bad` (the transform fails), then `hello world`.
- Expected: `omb.poison` receives only `world`. `DEV.OMB.DLQ` receives `bad` without changes (the original message, not a partly processed message). From PR #25, the failed transform is a message error. Thus `bad` goes to the dead-letter queue after the first attempt, not after the 2 retries.

### T-12 IBM MQ target writes plain MQSTR by default
- Class: `bridge.IbmMqMessageFormatIT.writesPlainMqstrWithoutRfh2ByDefault`
- Route: RabbitMQ `omb.fmt.mqstr` → `DEV.OMB.MQSTR` (no `message-format`, thus the default).
- Steps: publish the raw bytes `grüße aus rabbitmq` without content type (as producers without Java do). Receive from `DEV.OMB.MQSTR` with MQMD read on.
- Expected: MQMD format `MQSTR` (no RFH2 header). The body is the same as the sent text, also the umlauts (UTF-8).
- Mutation check (2026-12-09): with the MQSTR branch off, this test fails.

### T-13 IBM MQ target keeps JMS format when configured
- Class: `bridge.IbmMqMessageFormatIT.keepsJmsRfh2HeaderWhenConfigured`
- Route: RabbitMQ `omb.fmt.jms` → `DEV.OMB.JMS` with `message-format: jms`.
- Expected: MQMD format `MQHRF2`.

### T-14 Duplicates are delivered only once, ids stored in PostgreSQL
- Class: `bridge.DuplicateDetectionIT.deliversEachSourceMessageIdOnlyOnceAndStoresItPersistently`
- Route: RabbitMQ `omb.dedup` → `DEV.OMB.DEDUP`.
- Steps: publish `first` (id `id-1`), `duplicate of first` (id `id-1`), `second` (id `id-2`). Try to receive 3 messages (timeout 10 s). Query `CAMEL_MESSAGEPROCESSED`.
- Expected: exactly `first` and `second`. The table has `id-1` and `id-2` for the processor `dedup`.
- Mutation check (2026-12-09): with `skipDuplicate(false)` this test fails.

### T-15 Messages without id are never dropped as duplicates
- Class: `bridge.DuplicateDetectionIT.messagesWithoutIdAreNeverTreatedAsDuplicates`
- Steps: publish `no id` twice without message id; try to receive 3 messages (timeout 5 s).
- Expected: `no id` arrives twice.

### T-16 Expired processed ids are deleted
- Class: `idempotency.ProcessedIdCleanupIT.deletesOnlyIdsOlderThanRetention`
- Setup: retention `7d`; insert ids `old` (8 days) and `recent` (6 days) for processor `cleanup-test`.
- Steps: call `ProcessedIdCleanup.deleteExpired()`.
- Expected: only `recent` remains.

### T-17 SMB → RabbitMQ: files become messages in order and are moved to .done/<day>
- Class: `bridge.SmbToRabbitMqBridgeIT.filesBecomeMessagesInOrderAndAreMovedToDone`
- Route: SMB `test:/outbox` → RabbitMQ `omb.files` (default `after-read: move`).
- Steps: write `order-001.xml` … `order-003.xml`; receive 3 messages (timeout 20 s); list `outbox` and `outbox/.done/<today>`.
- Expected: bodies in file order; no `order-*` file left in `outbox`; all three in `outbox/.done/<today>` with unchanged content.
- Mutation check (2026-12-09): with files left in place (`noop=true`) instead of moved, this test fails.

### T-18 SMB source ignores hidden files
- Class: `bridge.SmbToRabbitMqBridgeIT.hiddenFilesAreIgnored`
- Steps: write `.upload-in-progress.xml`; wait 4 s.
- Expected: no message; the file is still in `outbox`.

### T-19 RabbitMQ → SMB: one complete file per message
- Class: `bridge.RabbitMqToSmbBridgeIT.eachMessageBecomesOneCompleteFile`
- Route: RabbitMQ `omb.to.files` → SMB `test:/inbox`, `file-name: msg-${header.CamelSpringRabbitmqMessageId}.txt`.
- Steps: publish `Lieferschein 1` (id `a1`) and `Lieferschein 2` (id `a2`); wait up to 15 s for the directory listing.
- Expected: `inbox` contains exactly `msg-a1.txt`, `msg-a2.txt` (no temporary `.omb-tmp-*` file left) with the sent content.
- Limitation: the bridge writes each file under a hidden temporary name and then renames it. Thus a reader never sees a half-written file. The test checks only that complete files remain. It does not check the intermediate state.

### T-20 `$simple{...}` file-name expressions from Spring configuration
- Class: `bridge.SmbFileNameIT.simpleExpressionsInSpringConfigurationAreEvaluatedByCamel`
- Route: RabbitMQ `omb.fn.dated` → SMB `test:/fn-dated`, `file-name: report-$simple{date:now:yyyy}-$simple{header.CamelSpringRabbitmqMessageId}.txt`.
- Steps: publish `annual report` with id `r7`.
- Expected: exactly one file `report-<current year>-r7.txt` with that content.

### T-21 Invalid SMB file name: message parked, not lost
- Class: `bridge.SmbFileNameIT.invalidFileNameIsRejectedAndMessageParkedInsteadOfLost`
- Route: RabbitMQ `omb.fn.bad` → SMB `test:/fn-bad`, `file-name: bad:name.txt`, 1 retry, dead letter RabbitMQ `omb.fn.dlq`.
- Expected: the message arrives in `omb.fn.dlq`; `fn-bad` contains no file.
- Background: the live check found this problem. Spring configuration changed `${date:now:...}` to `now:...`. Because of the colon, SMB wrote the content into an alternate data stream of an empty file. The bridge acknowledged the message, and the data was lost. Before the fix, this test failed.

### T-22 SMB file-name validation (unit test)
- Class: `bridge.SmbFileNameValidationTest#acceptsValidNames`, `#rejectsInvalidNames` (15 cases; T-124 adds more)
- Expected: names like `order-1.xml`, `Lieferschein 5001.txt`, `sub/dir/file.txt` are accepted; names containing `: * ? " < > | \`, a tab, or blank names are rejected.

### T-23 Health groups for Kubernetes probes
- Class: `ObservabilityIT.livenessIgnoresBrokersAndReadinessChecksThem`
- Expected: `/actuator/health/liveness` is `UP` and contains none of `rabbit`, `jms`, `db`. A broker outage must not restart the pod. `/actuator/health/readiness` is `UP` and contains `rabbit`, `jms` and `db`.

### T-24 Prometheus metrics per route
- Class: `ObservabilityIT.prometheusCountsDeliveredMessagesPerRoute`
- Route: RabbitMQ `omb.obs` → `DEV.OMB.OBS`.
- Steps: publish one message, receive it from IBM MQ, read `/actuator/prometheus`.
- Expected: `camel_exchanges_succeeded_total{...routeId="obs"...} 1.0` and JVM metrics (`jvm_memory_used_bytes`) are present.

### T-25 Helm chart render tests
- Script: `deploy/helm/omb/tests/test_chart.py` (13 tests, see also T-34, T-48 and T-118), run with `python3 -m unittest discover -s deploy/helm/omb/tests` (needs `helm`).
- Expected:
  - `helm lint --strict` passes.
  - The chart has one replica with the `Recreate` strategy. The chart refuses `replicaCount=2` with "replicaCount must be 1".
  - The liveness, readiness and startup probes on the `management` port use the actuator health groups.
  - The routes come from a ConfigMap at `/config`. `SPRING_CONFIG_ADDITIONAL_LOCATION` loads them.
  - The passwords come from the (existing) Secret through `secretKeyRef`, never from the ConfigMap.
  - The pod runs as non-root, with a read-only root filesystem, no privilege escalation and an `emptyDir` for `/tmp`.
  - The Service has Prometheus scrape annotations. The chart creates a `ServiceMonitor` only when it is enabled.

### T-26 to T-30 End-to-end test in kind
- Script: `e2e/kind-e2e.sh`. It creates or uses the kind cluster `omb-e2e` and loads the images. It deploys `e2e/infra.yaml` with RabbitMQ, IBM MQ, Samba and PostgreSQL. Then it installs the chart with `e2e/values-e2e.yaml`.
- T-26: the chart installs and the bridge pod becomes ready.
- T-27: a message put to IBM MQ `DEV.QUEUE.1` with `amqsput` arrives upper-cased in RabbitMQ `e2e.out`.
- T-28: a RabbitMQ message becomes file `inbox/e2e-k8s-1.txt` on the share; a file uploaded to `outbox` arrives in `DEV.QUEUE.2` and is moved to `outbox/.done`.
- T-29: the test deletes the bridge pod and publishes 20 messages while the pod is gone. The new pod writes all 20 files, and `e2e.in` is empty at the end. At no time is there more than one bridge pod.
- T-30: the test scales RabbitMQ to 0. The bridge pod becomes not ready, but Kubernetes does not restart it (restart count 0). When RabbitMQ is back, the pod becomes ready again.

### T-31 RabbitMQ dead letter carries failure details and is counted
- Class: `bridge.DeadLetterDetailsIT.rabbitMqDeadLetterCarriesFailureDetailsAndIsCounted`
- Route `dli-rabbit`: RabbitMQ `omb.dli.in` → missing queue `omb.dli.missing`, 2 retries from 50 ms, dead letter RabbitMQ `omb.dli.dlq`.
- Note: until PR #25, a failing transform caused the failure. Now that is a message error, and the bridge parks it after one attempt. Thus the test uses a failure of the surroundings to test the retries.
- Steps: check `/actuator/prometheus` shows `omb_dead_letters_total{route="dli-rabbit"} 0.0` before any failure; publish `bad`.
- Expected: `omb.dli.dlq` receives `bad` with headers `ombDeadLetterRoute=dli-rabbit`, `ombDeadLetterSource=rabbitmq:omb.dli.in`, `ombDeadLetterAttempts=3`, `ombDeadLetterKind=retries-exhausted`, `ombDeadLetterReason` containing `unroutable`, `ombDeadLetterFailedAt` between test start and now; the counter becomes `1.0`.
- First run before the implementation: failed (no metric, no headers). The first implementation reported `ombDeadLetterAttempts=1`, because `useOriginalMessage()` drops the redelivery header; the count is now kept in an exchange property.

### T-32 IBM MQ dead letter carries failure details as message properties
- Class: `bridge.DeadLetterDetailsIT.ibmMqDeadLetterCarriesFailureDetailsAsMessageProperties`
- Route `dli-mq`: RabbitMQ `omb.dli.mq.in` → missing queue `omb.dli.missing`, 1 retry, dead letter IBM MQ `DEV.OMB.DLQINFO` (default `message-format`, which is mqstr).
- Steps: publish `oops`; receive from `DEV.OMB.DLQINFO` with JMS and read all properties.
- Expected: body `oops`; properties `ombDeadLetterRoute=dli-mq`, `ombDeadLetterSource=rabbitmq:omb.dli.mq.in`, `ombDeadLetterAttempts=2`, `ombDeadLetterKind=retries-exhausted`, `ombDeadLetterReason` containing `unroutable`.
- Background: with plain MQSTR (`targetClient=1`, also with `messageBody=1`), IBM MQ removed all properties. The test failed until the bridge wrote IBM MQ dead letters in JMS format.

### T-33 Dead-letter details (unit test)
- Class: `bridge.DeadLetterDetailsTest` (3 tests)
- Expected:
  - The sources are `ibmmq:<queue>`, `rabbitmq:<queue>` and `smb:<connection>:<directory>`.
  - The reason is `<exception class>: <message>`, or `unknown` without an exception. The bridge cuts it to 1000 characters that end in `...`.
  - The bridge changes an IBM MQ dead-letter endpoint to JMS format. Other endpoints stay the same.

### T-34 Dead-letter alert rule (chart test)
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_dead_letter_alert_is_optional_and_fires_on_any_new_dead_letter`
- Expected: no PrometheusRule by default; with `metrics.prometheusRule.enabled=true` alert `OmbDeadLetters` uses `increase(omb_dead_letters_total[...]) > 0`, severity `warning`, and names the route in its summary. Failed before the template existed.

### T-35 to T-38 Dead letters: list, resend, delete
- Class: `deadletter.DeadLetterResendIT` (4 tests)
- Routes, each with 1 retry:
  - `rs-rabbit`: RabbitMQ → missing RabbitMQ queue, dead letter RabbitMQ.
  - `rs-mq`: IBM MQ → missing RabbitMQ queue, dead letter IBM MQ.
  - `rs-smb`: SMB `rs-in` → missing RabbitMQ queue, dead letter SMB `rs-dlq`.
- T-35 `rabbitMqDeadLettersAreListedResentAndDeleted`: the bridge parks two messages. Two listings return the same ids in the same order, so a listing removes nothing. The test then declares the target queue. A resend of the first message delivers exactly `first`. A delete of the second message removes it without delivery. Then the dead-letter queue is empty. A resend of a deleted id fails with `DeadLetterNotFoundException`.
- T-36 `ibmMqDeadLetterIsResentToTheSourceQueue`: the parked message shows `ombDeadLetterSource=ibmmq:DEV.OMB.RS.IN`; after resend it is delivered and the dead-letter queue is empty.
- T-37 `smbDeadLetterFileIsResentToTheSourceDirectoryUnderItsName`: the list shows the dead letter as `order-1.txt`. After the resend, the bridge delivers the file. The file is gone from `rs-dlq` and is in `rs-in/.done/<today>` under its original name.
- T-38 `unknownRoutesAndRoutesWithoutDeadLetterAreRejected`: unknown route → `DeadLetterNotFoundException`; id `../etc/passwd` → `IllegalArgumentException` (no path traversal or JMS selector injection).
- Found during the work: a listing of RabbitMQ dead letters left them unacknowledged. Spring caches channels, and when it closes a cached channel, the messages do not go back. Now the bridge rejects them with requeue. Before the fix, T-35 failed.

### T-39 to T-44 Web UI
- Class: `ui.WebUiIT` (6 tests, MockMvc against the full application).
- Route `ui-rabbit`: RabbitMQ → queue that is missing at the start, dead letter RabbitMQ `omb.ui.dlq`.
- Local users: `vera` (viewer, bcrypt hash) and `olga` (operator, `{noop}`).
- T-39 `anonymousUsersMustLogIn`: `/` redirects to `/login`; the login page has the form. (Probes and metrics moved to the management port: T-04, T-23, T-129.)
- T-40 `localUsersLogInWithHashedOrPlainPasswordsAndWrongPasswordsFail`: both users log in with their roles; wrong password and unknown user are refused.
- T-41 `viewerSeesRoutesAndConnectionsButCannotOperate`: the overview shows the route, source, target, `Started` and the connections. The bridge refuses stop, dead letters and audit log (403 each). The route continues to run.
- T-42 `operatorStopsAndStartsARouteThatStaysStoppedAcrossRestartsAndIsAudited`: the bridge refuses a POST without CSRF token. Stop gives Camel status `Stopped` and `OMB_ROUTE_STATE.stopped = true`. Start gives `Started` and `false`. The audit log has `route.stop` and `route.start` by `olga`.
- T-43 `operatorReviewsResendsAndDeletesDeadLettersAndAdminSeesTheAuditLog`: the dead-letter page shows the two messages with their reason. The overview counts them as dead letters, not as delivered.
  - Found in the live check: Camel counts a dead-lettered message as a completed exchange. Thus the first version showed it as delivered.
  - Resend delivers `keep me`, and delete removes `drop me`. The audit page of the admin shows the two actions with user and ids.
- T-44 `htmlIsEscaped`: a message body `<script>alert(1)</script>` is shown escaped on the dead-letter page.

### T-45 OIDC role mapping (unit test)
- Class: `ui.OidcRoleMapperTest` (4 tests)
- Expected: default role names in claim `roles`; nested claim `realm_access.roles`; configured group names and single-string claims; missing or malformed claims give no role.

### T-46 Stopped route stays stopped after restart
- Class: `ui.RouteStatePersistenceIT`
- Steps: before the application starts, `OMB_ROUTE_STATE` says route `rsp` is stopped and a message waits in its source queue.
- Expected: after start-up the route is `Stopped` and nothing is delivered within 3 s; after `RouteControl.start` the route runs and delivers the waiting message.

### T-47 Login with a real OIDC provider
- Class: `ui.OidcLoginIT` (3 tests), Keycloak 26.4 container with realm `omb` from `src/test/resources/keycloak/omb-realm.json`.
- Expected:
  - The login page shows "Log in with Keycloak".
  - `kate` (realm role `omb-operator`) logs in through the Keycloak login form. She sees the overview as operator, with a Stop button.
  - Keycloak authenticates `nora` (no bridge role), but the bridge gives 403.

### T-48 Web UI settings in the Helm chart (chart tests)
- Script: `deploy/helm/omb/tests/test_chart.py`, tests `test_web_ui_*` and `test_created_secret_holds_the_oidc_client_secret`
- Expected:
  - The bridge reads local users from the Secret in `ui.usersSecret`. The chart mounts it at `/config-users` and adds it to `SPRING_CONFIG_ADDITIONAL_LOCATION`.
  - OIDC settings become `SPRING_SECURITY_OAUTH2_CLIENT_*_SSO_*` and `OMB_UI_OIDC_*` variables. The client secret comes from the Secret.
  - The chart refuses OIDC without issuer or client id.
  - The Secret that the chart creates contains `OIDC_CLIENT_SECRET`.

### T-49 Configuration as YAML or JSON (unit test)
- Class: `config.ConfigCodecTest` (10 tests)
- Expected:
  - The same configuration from YAML and from JSON is equal.
  - Write and read again gives the same text (canonical form without defaults).
  - The codec reports unknown keys with their path and the allowed keys (`omb.routes[0].taget: unknown setting (allowed: ...)`).
  - Model errors name the property. The codec reports syntax errors and documents without the root key `omb`.
  - `omb: {}` is an empty configuration.
  - The codec can read `config/example-routes.yml` and `e2e/values-e2e.yaml`.
  - The codec refuses YAML tags that create objects.
  - A seed file (Spring `application.yml`) adds only `omb.routes` and `omb.smb`. The codec still reports its unknown keys under routes.
  - The codec reads and writes Service Bus connections (connection string or namespace) and endpoints (topic, subscription, `sessions: true`). It leaves out `sessions: false`.

### T-50 Rules for stored configuration (unit test)
- Class: `config.ConfigRulesTest` (7 tests)
- Expected:
  - SMB passwords must be empty or a reference such as `${OMB_SMB_NAS_PASSWORD}`. For a plain password, the error names the reference to write.
  - The referenced variable must exist. The running bridge gets the resolved references.
  - The export masks plain passwords as `******`.
  - The rules refuse `${...}` in host, queue and other names. Camel expressions in `filter` and `file-name` can use it.
  - Service Bus connection strings follow the same rules as passwords: reference required, variable must exist, resolved, masked.
  - A namespace (Entra ID) needs no secret.

### T-51 JSON schema (unit test)
- Class: `config.ConfigSchemaTest` (4 tests)
- Expected:
  - The example configurations and the canonical output are valid against `config-schema/omb-config.schema.json`.
  - Documents with unknown keys, wrong types or missing required endpoint fields are not valid.
  - The properties of the schema agree with the record components of the configuration model. Thus schema and code always agree.
  - A Service Bus endpoint needs a connection and a queue or a topic. A Service Bus connection needs a connection string or a namespace.

### T-52 Which routes a change touches (unit test)
- Class: `configstore.RouteChangesTest` (3 tests)
- Expected: identical configurations have no changes. A changed SMB connection changes only the routes that use it. An unused connection changes no route. The list shows added, changed and removed routes separately (`added: new`, `changed: plain`, `removed: to-nas`).

### T-53 to T-59 Database mode: seed, validate, apply without restart, roll back, restore
- Class: `configstore.ConfigReloadIT` (7 ordered tests), `omb.config.source=database`, seed `src/test/resources/config/reload-seed.yml` with routes `keep`, `change` and `remove` (with dead letter), table `OMB_CONFIG_VERSION` dropped before the start.
- T-53: the seed becomes version 1 (`system`, active); export starts with `omb:`; mode is `database`; route `change` delivers to `omb.cr.change.out1`.
- T-54: a typo (`taget`) gives 400 with `omb.routes[2].taget`; a plain SMB password makes validation fail with `omb.smb.nas.password`; still one version, route `remove` still exists.
- T-55: validating a JSON body gives `valid`, a unified diff (`-        queue: omb.cr.change.out1`, `+    - id: added`, ...) and the changes `added: added`, `changed: change`, `removed: remove`; nothing is stored.
- T-56: apply with a comment gives version 2. Route `keep` is the same Camel route object, so it did not restart. `remove` and its dead-letter and resend routes are gone. Messages go through `change` (now to `out2`), `added` and `keep`, and nothing goes to the old targets. The comment is stored, and there is an audit entry `config.apply`.
- T-57: a change with a route that cannot start (Simple filter not valid) gives 409 with the route name `change`. There is no new version. The audit entry has the outcome `failed`. The previous route `change` delivers again.
- T-58: restoring version 1 gives version 3 with the same content and comment `restore of version 1`; route `remove` is back, `added` gone, `change` delivers to `out1`.
- T-59:
  - Operators get 403, and anonymous requests get 401 (no login redirect).
  - A session request without CSRF token gets 403.
  - HTTP Basic with a local admin works without CSRF token.
  - `?format=json` and `/api/config/schema` give 200. A wrong Basic password gives 401.
  - The audit log has the failed Basic login, but no entry for each successful Basic request.

### T-60 File mode: read-only, passwords masked
- Class: `configstore.ConfigFileModeIT` (default `omb.config.source=file`, route `file-route` to the SMB test share)
- Expected: the export contains the route and `password: '******'` but not the password; mode is `file`; `PUT` gives 409 naming `omb.config.source=file`; validation still works.

### T-61 Configuration source in the Helm chart (chart tests)
- Script: `deploy/helm/omb/tests/test_chart.py`, tests `test_configuration_source_*`, `test_database_source_*`, `test_unknown_configuration_source_is_refused`
- Expected: default `OMB_CONFIG_SOURCE=file` without seed file; `configSource=database` sets `OMB_CONFIG_SOURCE=database` and `OMB_CONFIG_SEEDFILE=file:/config/application.yml`; other values are refused.

### T-62 Unsafe seed file stops the start
- Class: `configstore.ConfigSeedIT`, `omb.config.source=database`, seed `src/test/resources/config/unsafe-seed.yml` (plain-text SMB password), table `OMB_CONFIG_VERSION` dropped before the start.
- Expected: the start fails with a message that names the seed file and `omb.smb.nas.password`. The bridge stores no version. Thus a stored version that the bridge cannot run does not block the next start.

### T-63 Form editing of the draft (unit test)
- Class: `configstore.DraftEditorTest` (9 tests)
- Expected:
  - The editor adds a new route at the end and leaves out empty fields.
  - A changed route keeps its position, also after a rename.
  - Missing settings, duplicate ids and unknown fields give errors, and the draft stays the same. You must correct a draft with errors first.
  - You can remove routes. The form fields of a route give the route again exactly.
  - You can add, edit and remove SMB connections, but not while a route uses them.
  - The draft keeps its format (YAML or JSON).
  - The form sends all fields. The editor leaves out the fields that are not for the endpoint type.
  - You can add, read and remove Service Bus connections (not while in use).
  - You can save and read a route with a Service Bus topic source (subscription, sessions) and a queue target.

### T-64 Connection test
- Class: `configstore.ConnectionTesterIT`
- Expected: one result for each endpoint, in route order.
  - OK: an existing RabbitMQ queue, an existing exchange and an IBM MQ source queue.
  - Fail: a missing RabbitMQ queue (the detail names it), a missing IBM MQ target queue (`2085`) and a missing exchange. SMB with a wrong password also fails.
  - A missing SMB target directory is OK, with the note that the bridge creates it at the first use.

### T-65 to T-70 Configuration editor in the web UI
- Class: `configstore.ConfigEditorIT` (7 ordered tests), database mode, seed `src/test/resources/config/editor-seed.yml`.
- T-65: admins see the editor with mode, active version, draft, route table, *Apply* and export links. The navigation shows *Configuration*. Operators get 403 and no link.
- T-66:
  - The page shows the Service Bus connections. The Service Bus connection form adds one with a namespace (shown as "Entra ID, ...").
  - The route form shows type `servicebus`, topic, subscription, sessions and the connection. The editor saves a Service Bus route to the draft.
  - The connection form and the route form show the values from the draft.
  - Save adds a route to the draft. A route without source queue shows errors and changes nothing. Remove of a route changes the draft.
  - The editor stores and starts nothing.
- T-67: validation shows the error path for a typo, or the changes and a coloured diff; the draft can be switched to JSON.
- T-68: the connection test reports the missing target queue as not found.
- T-69: *Apply* with a comment redirects with "Version 2 is active: added: ed-two", and the new route delivers. A draft with errors comes back with the errors, and no version is stored.
- T-70: the version list shows the comment. Version 2 shows its diff and no *Restore*, because it is active. You can restore version 1. This gives version 3 without route `ed-two`.

### T-71 Configuration editor in file mode
- Class: `configstore.ConfigFileModeIT`, test `theEditorValidatesButCannotApply`
- Expected: the page shows *Files · read-only*, the draft with masked password and *Validate*, but no *Apply*. A POST to `/config/apply` shows the error with `omb.config.source=file`.

### T-72 SMB source waits for stable files (unit test)
- Class: `bridge.SmbSourceUriTest` (2 tests)
- Expected: without `stable-for`, the SMB source reads files that did not change for 1000 ms. With `stable-for: 30s`, it uses 30000 ms. The read-lock timeout is always 10 s longer than that. If not, Camel never reads the file.

### T-73 SMB source honours stable-for
- Class: `bridge.SmbStableForIT`, route `slow-files` (SMB `slow` → RabbitMQ `omb.slow.files`) with `stable-for: 5s`
- Expected: the bridge does not deliver a new file within 3 s. It delivers the file within 15 s, but not earlier than 5 s after the write. Mutation check: with the minimum age fixed at 1000 ms, the test fails.

### T-74 Dead-letter retention
- Class: `deadletter.DeadLetterRetentionIT`, with four routes that fail into dead letters:
  - RabbitMQ, IBM MQ (`DEV.OMB.RT.DLQ`) and SMB (`rt-dlq`) with `retention: 3s`.
  - `rt-keep` (RabbitMQ) without retention.
  - The schedule of the job is 1 h, and the test starts the job itself.
- Expected:
  - Each route gets one dead letter `old`, and after 3.5 s one `new`.
  - The run deletes exactly `old` on the three routes with retention, and nothing on `rt-keep`.
  - `omb_dead_letters_expired_total` counts 1. The audit log has `dead-letter.expire` by `system` for the three routes.
  - A second run deletes nothing.
  - The dead-letter page shows "deleted 3s after" and "Expires".
  - Mutation check: when the job ignores the age, the test fails, because the job also deletes `new`.

### T-75 Service Bus configuration (unit test)
- Class: `config.ServiceBusConfigTest` (7 tests)
- Expected:
  - A Service Bus connection has a connection string (SAS) or a namespace (Entra ID). It cannot have the two or none.
  - A namespace must be a host name. The connection string never shows in `toString()`.
  - An endpoint needs a connection and a queue or a topic. A subscription is allowed only with a topic. `sessions` is false by default.
  - The rules refuse topic, subscription and sessions on other endpoint types, and `message-format` on Service Bus.
  - A topic source needs a subscription. A topic target needs none.
  - A Service Bus dead-letter endpoint must be a queue without sessions.
  - Routes must refer to a defined connection (`omb.servicebus.<name>`).

### T-76 Service Bus source and target (unit test)
- Class: `bridge.ServiceBusEndpointTest` (4 tests)
- Expected:
  - A queue source uses peek-lock, one message at a time, no prefetch, lock renewal for 7 days and the connection string.
  - A topic source with sessions reads subscription `omb`, up to 8 sessions in parallel with one message each. It signs in with Entra ID (`AZURE_IDENTITY`, namespace), without connection string.
  - A message gets the source id as `MessageId` and `text/plain` for text. The source id and the dead-letter details are application properties. There are no other headers.
  - A session target keeps the incoming session id. If there is none, it uses the route id.
  - The bridge sends bytes as `application/octet-stream`.

### T-77 Service Bus with the emulator
- Class: `bridge.ServiceBusBridgeIT` (7 tests), with these routes:
  - `sb-to-rabbit`: queue `sb.in` → RabbitMQ.
  - `rabbit-to-sb`: RabbitMQ → queue `sb.out`.
  - `topic-to-sessions`: `sb.topic`/`omb` → session queue `sb.session.out`.
  - `sessions-to-rabbit`: session queue `sb.session.in` → RabbitMQ.
  - `lock-to-rabbit`: `sb.lock` → RabbitMQ queue that is missing at the start, retries every 1 to 2 s.
- Expected:
  - 30 queue messages arrive in order. Then `sb.in` is empty (completed).
  - 20 RabbitMQ messages arrive in order. The RabbitMQ message id is the `MessageId` and an application property.
  - With duplicate detection on `sb.out`, Service Bus drops a second send with the same source id.
  - 10 topic messages arrive in order in session `topic-to-sessions`. Two mixed sessions (`a`, `b`) each arrive in order.
  - The route retries for 15 s (three lock durations), and the bridge renews the lock. When the target queue is available, the two messages arrive one time and in order. `sb.lock` and its dead-letter queue are empty. The queue allows one delivery, so an expired lock moves the message to the dead-letter queue.
  - The connection test reports a readable queue, a writable topic and a readable session queue. It only peeks the waiting message, and the message is still there after the test.
  - The connection test also reports a missing queue, a missing subscription and a namespace that does not answer. For a session source, "no session waiting" must not count as reachable.
- Mutation checks:
  - Without lock renewal (`maxAutoLockRenewDuration=0`), the lock test fails.
  - Without `MessageId`, the message-id test and the duplicate-detection test fail.
  - When each timeout counts as "no session waiting", the connection test fails. The live check found this: it reported an Entra ID namespace that did not answer as OK.

### T-78 Azure workload identity in the Helm chart (chart test)
- Script: `deploy/helm/omb/tests/test_chart.py`, test `test_azure_workload_identity_uses_the_given_service_account_and_pod_label`
- Expected: by default, the chart sets no service account. The chart puts `serviceAccountName` and `podLabels` (for example `azure.workload.identity/use: "true"`) on the pod. The selector labels stay the same. The test failed before the chart change (`KeyError: 'serviceAccountName'`).

### T-79 Service Bus dead letters
- Class: `deadletter.ServiceBusDeadLetterIT` (4 tests), with no retries and these routes:
  - `to-sb-dlq`: RabbitMQ → missing queue, dead letters in Service Bus `sb.dlq`.
  - `from-sb`: Service Bus `sb.dl.src` → missing queue, dead letters in RabbitMQ.
  - `from-topic`: `sb.topic.dl`/`omb`, dead letters in `sb.dlq.topic` with `retention: 3s`.
  - `from-session`: session queue `sb.session.dl`, dead letters in RabbitMQ.
- Expected:
  - The list shows five failed messages in order, with id `ombDeadLetterId`, route, reason, text flag and parking time. A listing removes nothing.
  - The test deletes the third, the fourth and then the first message (the first delete put it aside). `dl-2` and `dl-5` remain. The bridge does not find a deleted id again.
  - `sb.dlq` allows two deliveries, and its own dead-letter queue stays empty. Thus the messages that the bridge passed did not use up the deliveries.
  - A resent dead letter fails again, and the bridge parks it again with a new id.
  - The bridge resends a dead letter of a Service Bus source to the queue. It delivers the message when the target is available.
  - The bridge refuses a resend of a dead letter of a topic source and keeps it. It expires after 3 s.
  - A dead letter from session `customer-42` has `ombDeadLetterSessionId`. The test resends it while the route is stopped. Then it is in session `customer-42` of the source queue.
- Mutation checks:
  - Abandon in place of defer for passed messages makes the first test fail. Service Bus moved `dl-1` away after two deliveries.
  - Without the copy of `ombDeadLetterSessionId` back on resend, the session test fails.

### T-80 Local quick start logins
- Class: `dev.DevQuickstartIT` (11 tests). The bridge starts with `config/dev-local.yml` and `config/dev-oidc.yml`, with the issuer moved to the random port of the test Keycloak. Keycloak 26.4 uses the dev realm `dev/keycloak/omb-realm.json`.
- Expected:
  - `ada`, `otto` and `vera` log in through the local form with their documented passwords. They see the overview as admin, operator and viewer.
  - A wrong password goes back to `/login?error`. The login page shows "Log in with Keycloak".
  - `kim`, `kate` and `vic` log in through Keycloak as admin, operator and viewer.
  - `gus` logs in as operator through the group `/IT/omb-operators`.
  - `nora` (no bridge role) and `pat` (only in `/Partners/omb-operators`) get 403.
- Mutation check: with `ada` changed to operator in `config/dev-local.yml` the local login test fails.

### T-81 Local quick start files fit together
- Class: `dev.DevSetupTest` (5 tests).
- Expected:
  - The `keycloak` service of `docker-compose.yml` runs only with profile `keycloak`. It imports `dev/keycloak/omb-realm.json` (the file exists) with `start-dev --import-realm`. It listens on port 8180, which is the port of the issuer in `config/dev-oidc.yml`.
  - The `rabbitmq` service mounts `dev/rabbitmq/`. Its definitions declare each RabbitMQ queue of `config/example-routes.yml` as durable. They also add the `omb` user with full permissions on `/`, because definitions that RabbitMQ loads at boot replace the default user.
  - `ibmmq` and `servicebus-sql` run with `platform: linux/amd64`. Their images have no arm64 variant, and without this setting Docker on Apple silicon refuses them.
  - The first two tests failed before the files existed. The platform test failed before `docker-compose.yml` set the platform.
  - The shell blocks (` ```sh `) of the guides in `DocsStyleTest.STE_GUIDES` contain no `#` comments. Before 0.3.7, these guides were `README.md` and `docs/start-dev.md`. zsh, the default shell on macOS, gives a pasted `# comment` to the command as arguments. This test failed on 15 lines with comments before the rewrite of the guides.
  - `docs/start-dev.md` explains `Could not find a valid Docker environment`. It shows the `DOCKER_HOST` export from the current Docker context. With this export, `mvn verify` passed on a MacBook Air (2026-12-10). This test failed before the guide had it.

### T-82 DPCU loopback test setup fits together
- Class: `dev.LoopbackSetupTest` (15 tests), reads `config/loopback-test.yml` with the configuration editor's codec and runs `dev/loopback-setup.sh --dry-run`.
- Expected:
  - The configuration has exactly six routes:
    - `DPCU1-smb-to-ibm`: `smb_to_DPCU1` → `ibm_to_DPCU1`.
    - `DPCU1-ibm-to-smb`: `ibm_from_DPCU1` → `smb_from_DPCU1`.
    - `DPCU2-smb-to-rabbit`: → exchange `rabbit_to_DPCU2`.
    - `DPCU2-rabbit-to-smb`: `rabbit_from_DPCU2` →.
    - `DPCU3-smb-to-asb`: → topic `asb_to_DPCU3`.
    - `DPCU3-asb-to-smb`: subscription `asb_from_DPCU3` →.
  - Each route has a dead-letter queue on the system of its pair. The two DPCU2 routes share `rabbit_dlq_DPCU2`. All other routes have their own queue.
  - Each route has 3 redeliveries, so failed messages get to the dead-letter queue.
  - Each SMB endpoint uses its own SMB connection to the share with the same name on `localhost:1445`.
  - The configuration passes the editor rules, so `PUT /api/config` accepts it.
  - The dry run adds a share section for each of the six shares and reloads Samba.
  - The dry run defines `ibm_to_DPCU1`, the alias `ibm_from_DPCU1` and the two IBM MQ dead-letter queues with authority for `app`. It declares the RabbitMQ queues, the fanout exchange and its binding.
  - `dev/servicebus-emulator.json` defines the topic, the subscription and the two Service Bus dead-letter queues.
  - An unknown option exits with 2 and shows the usage.
  - The script uses no bash function that is not in the bash 3.2 of macOS. Thus it has no associative arrays, negative array indexes, case conversion, `mapfile`/`readarray`, `|&` or `&>>`. It does not use GNU `date +%N`.
  - When you start it with `sh` (dash on Linux), it starts again with bash and shows the same dry run.
  - A pasted `# comment` (`#` as first argument) exits with 2 and explains the zsh behavior.
  - The dry run waits for the RabbitMQ management API (`GET /api/overview`) before the first queue.
  - Hints show the command on a line of its own and without quotes. If you copy a command together with its closing quote, zsh waits at `quote>`. Two examples:
    - A fake `docker` that reports no running service makes the script show `docker compose --profile servicebus up -d` alone on a line.
    - The zsh comment hint shows `setopt interactivecomments` alone on a line.
- All tests failed before the files existed.
- The redelivery test failed while the routes used the default. The default is retry forever, so the dead-letter queues were never used.
- The IBM MQ test failed while the script gave authority to the group `mqclient`. The developer image does not have this group.
- The bash 3.2 test failed on the negative array index, the associative array and `%N`. These stopped the script on a MacBook Air.
- The dead-letter test failed before pair DPCU2 used the shared queue (2026-12-11).


### T-83 Named RabbitMQ and IBM MQ connections in the configuration (unit test)
- Class: `config.NamedConnectionConfigTest` (15 tests).
- Expected:
  - A RabbitMQ connection needs `host` and `username`. The port is 5672 by default and must be 1 to 65535. The virtual host is `/` by default.
  - An IBM MQ connection needs `queue-manager`, `channel` and `conn-name`.
  - The two kinds of connection do not show their password.
  - An endpoint without `connection` (or with `connection: default`) uses `default`.
  - The rules refuse a route that names a connection that is not defined. The error gives the path where you define it. A RabbitMQ connection does not count for an IBM MQ endpoint.
  - The name `default` is reserved. Names can have letters, digits, `-` and `_`.
  - A configuration without named connections reads as before.
  - YAML and JSON round trips give the same text and leave out defaults.
  - The codec reports unknown connection settings and the deployment setting `omb.ibmmq.queue-manager` with their path.
  - A seed from a Spring file takes `omb.rabbitmq.connections` and `omb.ibmmq.connections`, but not the settings of the default connection.
  - In database mode:
    - Passwords must be `${VAR}` references to variables that are set.
    - The rules refuse `${...}` in all other connection settings.
    - The running bridge gets the resolved references.
    - The export masks plain passwords.
  - The JSON schema accepts the example and the canonical output. It refuses missing, unknown and incorrect settings, incorrect names and the deployment settings under `omb.ibmmq`.
  - `config.ConfigSchemaTest` checks that `rabbitmqConnection` and `ibmmqConnection` have exactly the settings of the model.
- Written before the configuration model existed.

### T-84 Named connections in routes, route changes and the editor (unit tests and web UI)
- Classes: `bridge.NamedConnectionRoutesTest` (3 tests, no broker needed), `configstore.RouteChangesTest#aChangedRabbitMqOrIbmMqConnectionChangesOnlyTheRoutesThatUseIt`, `configstore.DraftEditorTest` (2 new tests), `configstore.ConfigEditorIT#namedRabbitMqAndIbmMqConnectionsCanBeEditedWithTheForms`.
- Expected:
  - Endpoints without connection keep the URIs `ibmmq:queue:...` and `spring-rabbitmq:default?...`. They open no named connection.
  - A named connection gets its own Camel component (`ibmmq-central-1`, `spring-rabbitmq-partner-2`). All routes that use the connection share the component.
  - An IBM MQ component has a transacted JMS configuration over a cached connection factory. A RabbitMQ component has a factory with the configured host, port and virtual host, with publisher confirms and returns.
  - Changed settings get a new component. The old component stays until a call of `retain` with the new configuration. Then the bridge removes it. When no route is left, the bridge removes all named components.
  - A changed RabbitMQ or IBM MQ connection changes only the routes that use it. A move of an endpoint to another connection does the same.
  - The editor adds, changes, renames and removes the two kinds of connection. It keeps the `connection` of RabbitMQ and IBM MQ endpoints. Empty means default.
  - The editor refuses to remove a connection in use, and refuses the name `default`.
  - The web page shows the default connections as read-only rows and the address of named connections. The route form shows the named connections.
  - The page shows endpoints as `ibmmq:central:IN`. The validation refuses a plain password.
- Mutation check: when every IBM MQ endpoint is given the default component, two tests of `NamedConnectionRoutesTest` fail.

### T-85 Routes across two RabbitMQ brokers and two IBM MQ queue managers
- Class: `bridge.NamedConnectionsIT` (5 tests), file mode, with `${...}` references as passwords and these routes:
  - `qm1-to-partner`: default QM1 `DEV.OMB.NC.IN` → RabbitMQ `partner` (second broker), `nc.out`.
  - `partner-to-central`: second broker `nc.in` → IBM MQ `central` (QM2), `DEV.OMB.NC.OUT`.
  - `central-poison`: QM2 → `partner` queue `nc.late`, missing at the start. 1 redelivery, dead letters to QM2 `DEV.OMB.NC.DLQ`.
- Expected:
  - Each message arrives on the broker or queue manager that the target names. The queues exist only there.
  - The bridge parks the poison message on QM2 with `ombDeadLetterSource` `ibmmq:central:DEV.OMB.NC.POISON`. It shows the message through the named connection. When `nc.late` exists, it resends the message through the connection, and the message arrives there.
  - The connection test passes for each endpoint. `DEV.OMB.NC.OUT` exists only on QM2.
  - With a wrong password for `central`, the connection test fails for each `central` endpoint with MQ reason 2035. It opens no connection for the running routes.
  - Readiness is UP and shows `rabbitConnections.partner` and `ibmmqConnections.central` as UP.

### T-86 Named connections changed at runtime (database mode)
- Class: `configstore.NamedConnectionsReloadIT` (4 tests, in order), route `reload` from RabbitMQ `partner` to IBM MQ `central` (QM2).
- Expected:
  - The rules refuse a plain RabbitMQ password, and no connection opens.
  - When the test adds the route with `partner` on the first broker, a message goes through immediately.
  - The test moves `partner` to the second broker. The result is `changed: reload`. Then the message comes from the second broker, and a message on the first broker stays there. Only one RabbitMQ component for `partner` is left.
  - Remove of the route closes the two named connections and removes their components.
  - The bridge stores four versions. The export keeps the password reference.
- Mutation check: without closing unused connections after applying (`MessagingConnections.retain`), the last two tests fail.

### T-87 TLS settings in the configuration (unit test)
- Class: `config.TlsConfigTest` (10 tests); `config.ConfigSchemaTest` checks that the schema definition `tls` lists exactly the settings of `TlsSettings`.
- Expected:
  - A `tls` block switches TLS on. `enabled` and `verify-hostname` are true by default.
  - The block needs exactly one of `ca` and `truststore`. `certificate` and `private-key` are allowed only together, and not together with `keystore`. With `enabled: false`, the rules check nothing.
  - The rules refuse `cipher-suite` and `peer-name` for RabbitMQ. IBM MQ with TLS needs a `cipher-suite`.
  - Connections without `tls` do not change.
  - The connection settings and the TLS settings do not show passwords.
  - YAML and JSON round trips give the same text and leave out defaults. The codec reports unknown TLS settings and incorrect combinations with their path.
  - In database mode:
    - TLS passwords must be `${VAR}` references (`truststore-password`, `private-key-password`, `keystore-password`).
    - Files must exist. The rules refuse `${...}` in paths.
    - The running bridge gets the resolved references. The export masks plain passwords.
  - The JSON schema accepts the example and the canonical output. It refuses unknown settings and a `verify-hostname` that is not a boolean.
- Written before the model existed (did not compile).

### T-88 SSL contexts from PEM and PKCS12 files (unit test)
- Class: `tls.TlsContextsTest` (7 tests), with certificates generated by `support.TestCertificates` (Bouncy Castle, test scope only) and TLS handshakes against a local `SSLServerSocket`.
- Expected:
  - The bridge trusts the CA from a PEM file and refuses a server certificate of another CA.
  - A server that requires a client certificate refuses a client without one. It accepts the client certificate from PEM files, from a PKCS12 keystore (with a PKCS12 truststore), and with an encrypted PEM key and its password.
  - The IBM MQ socket factory verifies the host name. It also does this on top of a plain socket, as the IBM MQ client uses it. `verify-hostname: false` switches this off.
  - A missing file, a file without PEM certificate and a wrong store password each give a message that names the setting and the file.
  - The expiry metric gets the loaded CA and client certificates.
- Mutation check: without the host name verifying socket factory, `verifiesTheHostNameUnlessSwitchedOff` fails.

### T-89 Certificate expiry metric (unit test)
- Class: `tls.TlsCertificateMetricsTest` (4 tests).
- Expected:
  - `omb_tls_certificate_expiry_seconds` has the labels `system`, `connection` and `certificate` (`ca`, `client`). It shows the seconds until the first certificate expires. For an expired certificate, the value is negative.
  - Without a client certificate, there is no `client` row.
  - When the bridge registers a connection again, the new values replace the old values. When it removes the connection, it removes the values.
  - Connections without TLS or with `enabled: false` do not show.

### T-90 RabbitMQ and IBM MQ connections over TLS
- Class: `tls.TlsConnectionsIT` (10 tests) against `support.TlsBrokers`. The test uses the factories of the bridge.
  - Two RabbitMQ brokers with AMQPS only: one with an optional client certificate, one with a required client certificate.
  - IBM MQ queue manager QM3 with TLS on `DEV.APP.SVRCONN`, and channel `OMB.MTLS.SVRCONN` with `SSLCAUTH(REQUIRED)`.
  - The server certificates name only `localhost`.
- Expected for RabbitMQ:
  - A message round trip works with the CA from PEM. Without TLS, there is no connection.
  - Mutual TLS refuses a client without certificate. It works with PEM files and with PKCS12 files.
  - Host name verification refuses `127.0.0.1`. With `verify-hostname: false`, the connection works.
  - The client refuses a server of another CA (`unable to find valid certification path`).
- Expected for IBM MQ:
  - A round trip works with the CA from PEM and cipher suite `TLS_AES_256_GCM_SHA384`. Without TLS, the channel refuses (reason 2397).
  - The mutual TLS channel refuses a client without certificate. It accepts the PKCS12 keystore.
  - The test changes the queue manager certificate to one for `mq.example` (with `ALTER QMGR CERTLABL`). Host name verification then refuses `localhost`. Without verification, the connection works.
  - `peer-name: CN=localhost` works. The client refuses `CN=qm.example` (reason 2398).
  - The client refuses a server of another CA.
- Found during the work:
  - The RabbitMQ client switches host name verification on in `useSslProtocol(SSLContext)` and `setSslContextFactory`. Thus `verify-hostname: false` sets only the socket factory.
  - The IBM MQ client resolves `127.0.0.1` back to `localhost` before the handshake. Thus the IBM MQ host name test uses a second certificate.

### T-91 The bridge with TLS everywhere
- Class: `tls.TlsBridgeIT` (3 tests):
  - Default RabbitMQ (`omb.rabbitmq.tls`) and default IBM MQ QM3 (`omb.ibmmq.tls`) over TLS.
  - Named RabbitMQ connection `partner` with mutual TLS from PEM files.
  - Routes QM3 → `partner` and default RabbitMQ → QM3.
- Expected:
  - Messages go in the two directions.
  - Readiness is UP with `rabbit`, `jms` and `rabbitConnections.partner`.
  - The connection test passes for all four endpoints.
  - `/actuator/prometheus` shows `omb_tls_certificate_expiry_seconds` for `rabbitmq/default/ca`, `ibmmq/default/ca`, `rabbitmq/partner/ca` and `rabbitmq/partner/client`, and nothing more.

### T-92 Helm chart: TLS Secrets, default connections and expiry alert
- Class: `deploy/helm/omb/tests/test_chart.py` (4 new tests).
- Expected:
  - Without `tls.secrets`, there is no TLS volume.
  - The chart mounts each entry read-only at its `mountPath` with `defaultMode` 0440. It refuses an entry without `secretName` or `mountPath`.
  - `rabbitmq.tls` and `ibmmq.tls` become environment variables such as `OMB_RABBITMQ_TLS_PRIVATEKEY`. Spring binds this variable to `omb.rabbitmq.tls.private-key`.
  - The PrometheusRule has `OmbTlsCertificateExpiresSoon` on `omb_tls_certificate_expiry_seconds < 14 days`. With `certificateExpiryDays=30`, it is 30 days.
- All 4 failed before the chart changes.

### T-93 Local TLS setup fits together
- Class: `dev.DevTlsSetupTest` (5 tests), runs `dev/tls/generate-certs.sh` into a temporary directory.
- Expected:
  - The script creates the CA and the server certificates for RabbitMQ and IBM MQ. The names are `localhost`, `127.0.0.1` and `rabbitmq-tls` / `ibmmq-tls`. The IBM MQ subject is `CN=ibmmq-tls`.
  - It also creates a client certificate `CN=omb-bridge` and `client.p12`. The CA signs all certificates, and the bridge can read them.
  - A second run keeps the files. `--force` replaces them.
  - The compose profile `tls` mounts the generated folders where the brokers read them (IBM MQ as amd64).
  - The RabbitMQ configuration requires client certificates and defines `tls.in` and `tls.out`.
  - git ignores `dev/tls/certs/`.
  - `config/dev-tls.yml` uses the generated files and passes the editor rules.

### T-94 Editor forms for TLS
- Classes: `configstore.DraftEditorTest.editsTheTlsSettingsOfRabbitMqAndIbmMqConnections`, `configstore.ConfigEditorIT.tlsOfRabbitMqAndIbmMqConnectionsCanBeEditedWithTheForms`.
- Expected:
  - The form field `tls` has three values: `off` (no `tls` block, also with filled fields), `on`, and `kept` (the settings with `enabled: false`).
  - A clear checkbox writes `verify-hostname: false`. A ticked checkbox writes nothing (default).
  - A connection that the editor reads back gives `tls` = `on`/`off`/`kept` and the checkbox state.
  - The editor writes the IBM MQ cipher suite and peer name.
  - The editor refuses TLS without cipher suite with the message of the model. The draft does not change, and the form keeps the typed values.
  - The page has a TLS column: `mutual TLS, no host name check`, `TLS`, `off (settings kept)`, `off`.
  - A new form has TLS off and the checkbox ticked. The RabbitMQ form has no cipher suite field.

### T-95 Readable TLS errors
- Class: `tls.TlsErrorsTest` (7 tests), real TLS handshakes against a local server socket with test certificates.
- Expected:
  - Each of these gives its own sentence: an untrusted server certificate, an expired certificate, and a host name that is not in the certificate.
  - A server that requires a client certificate and a server without TLS also give their own sentence. The server without TLS answers like RabbitMQ with the AMQP header.
  - A `ca` that the bridge cannot read keeps the message of PR #22 (`tls.ca: cannot read … (file not found)`).
  - IBM MQ reasons 2397, 2398, 2393 and AMQ9503 get an explanation only for IBM MQ. Other errors give nothing.
- Found during the work: when a server closes after 4 bytes, the JDK reports `Remote host terminated the handshake`. With the 8 bytes that RabbitMQ sends, it reports `Unsupported or unrecognized SSL message`. The first case gets its own sentence.

### T-96 Connection test with TLS errors
- Class: `tls.ConnectionTesterTlsIT` (10 tests) against `support.TlsBrokers` and the plain RabbitMQ of `TestInfrastructure`, named connections only.
- Expected for RabbitMQ: TLS passes (`queue … exists`). These give the readable detail: another CA, `127.0.0.1`, and no client certificate on the mutual TLS broker. TLS against the plain port 5672 and a missing CA file also give it.
- Expected for IBM MQ: TLS passes. Another CA gives the untrusted sentence. `peer-name: CN=qm.example` gives reason 2398. The mutual TLS channel without client certificate gives the AMQ9503 sentence.
- Found while writing: the IBM MQ client reports a channel that requires a client certificate as reason 2059 with AMQ9503, not as 2397.

### T-97 Which routes share a dead-letter queue (unit test)
- Class: `config.DeadLetterSharingTest` (5 tests).
- Expected:
  - Routes share a dead-letter queue when type, connection and queue are equal.
  - An endpoint without `connection` and an endpoint with `connection: default` use the same connection.
  - These are not shared: the same queue name on another connection or system, and another case for RabbitMQ.
  - A route without dead-letter endpoint and an unknown route are not shared.
  - The rules refuse two routes with the same SMB dead-letter directory (`errors` and `/Errors/`). The error names the two route ids.
  - The rules accept separate SMB directories and shared queues.
- Red result: the test failed against an empty `DeadLetterSharing` that reported nothing as shared. There were 2 failures and 1 error. The error came from a test helper that made a route without dead letter, but with finite retries. The helper is now correct.

### T-98 Routes sharing a RabbitMQ dead-letter queue
- Class: `deadletter.SharedDeadLetterIT#routesSharingARabbitMqQueueOnlyTouchTheirOwnDeadLetters`; routes `sh-rabbit-a` and `sh-rabbit-b` with missing targets park dead letters in `omb.sh.dlq`, `sh-rabbit-b` with `retention: 1s`.
- Set-up: the test first puts two messages into the queue: one without headers, and one with an `ombDeadLetterRoute` of a removed route. Then the bridge parks `b1`, `a1`, `b2`.
- Expected: `a` lists only `a1`, `b` only `b1`, `b2` (in order; `list(b, 1)` gives `b1`); `a` is shared with `b`; 2 unassigned messages. Resending or deleting `b`'s dead letters or the removed route's message through `a` gives "not found" and leaves them in place. `a1` is resent to `a`'s target. The retention job deletes `b`'s two dead letters only; the two unassigned messages are still in the queue, in order.
- Before the implementation: `b`'s list held the foreign messages, so the test timed out waiting for exactly `b`'s dead letters.

### T-99 Routes sharing an IBM MQ dead-letter queue, and the dead-letter page
- Class: `deadletter.SharedDeadLetterIT#routesSharingAnIbmMqQueueOnlyTouchTheirOwnDeadLettersAndThePageSaysSo`; routes `sh-mq-a` and `sh-mq-b` share `DEV.OMB.SH.DLQ`.
- Expected:
  - Each route shows only its own dead letter (message selector on `ombDeadLetterRoute`).
  - A plain MQSTR message that the test puts by hand counts as 1 unassigned.
  - The dead-letter page of `sh-mq-a` (operator) shows the message of `a` and "Shared with route `sh-mq-b`". It also shows "1 message in this queue belongs to none of these routes". It does not show the message of `b`.
  - A delete of the dead letter of `b` through `a` in the web UI leaves it in place.
  - The bridge resends the message of `b` to its target and deletes the message of `a`.
  - Expiry for `a` deletes nothing more. The message from the test is still in the queue.
- Before the implementation: the test timed out, because both routes listed all three messages.

### T-100 A route with its own dead-letter queue is unchanged
- Class: `deadletter.SharedDeadLetterIT#aRouteWithItsOwnQueueStillListsMessagesWithoutRoute`; route `sh-own` with `omb.sh.own.dlq`.
- Expected: a message without `ombDeadLetterRoute` is listed as before; not shared, 0 unassigned; the page has no sharing note.

### T-101 Routes sharing a Service Bus dead-letter queue
- Class: `deadletter.SharedServiceBusDeadLetterIT`, emulator queue `sb.dlq.shared` (added to `src/test/resources/servicebus/emulator-config.json`); routes `sb-shared-a` and `sb-shared-b`.
- Expected:
  - The test adds a message without route and the dead letters `b1`, `a1`, `b2`, `a2`, in this order. Each route shows only its own two, and 1 is unassigned.
  - A delete of `b1` through `a` gives "not found".
  - A delete of `a2` passes and defers the other messages.
  - `b` still shows `b1` and `b2`. It resends `b2` (taken by its sequence number) to its target and deletes `b1`.
  - `a` deletes `a1`. The two lists are empty, and the unassigned message stays.
- No clean red result: in the run before the implementation, this class failed for an unrelated cause. Maven compiled the store classes again while it ran. The RabbitMQ and IBM MQ classes above show the missing filter.

### T-102 Which failures are message errors (unit test)
- Class: `bridge.MessageErrorsTest` (8 tests).
- Expected message errors:
  - `MessageErrorException` (filter, transform, SMB file name), also when wrapped several levels deep.
  - Camel type-conversion failures and character-coding errors.
  - IBM MQ reasons 2030 and 2031, as `MQException` linked to a `JMSException` and as text (`MQRC_MSG_TOO_BIG_FOR_Q`).
  - The RabbitMQ text `larger than configured max size` (the words of `rabbit_channel.erl`).
  - Service Bus `LINK_PAYLOAD_SIZE_EXCEEDED`.
- Expected other errors: IBM MQ 2035 (not authorized) and 2009 (connection broken), RabbitMQ unroutable and confirm timeout, and Service Bus timeout. Also connection refused, other exceptions and `null`.
- Own classes count with subclasses and when wrapped, together with the built-in classes. A cause cycle ends.
- 6 of 8 tests failed against a classifier that recognised nothing; the outage and cause-cycle tests expect "no" and passed.

### T-103 Own message-error classes in the configuration and the editor (unit tests)
- Classes: `config.MessageErrorConfigTest` (4 tests), `configstore.DraftEditorTest#ownMessageErrorClassesSurviveTheRouteForm`, `bridge.SmbFileNameValidationTest` (now expects `MessageErrorException`).
- Expected:
  - The codec reads `redelivery.dead-letter-immediately-on` from YAML, writes it back and reads it again with no change (YAML and JSON).
  - Without the setting, the codec writes nothing. The 3-argument policy is equal to the 4-argument policy with an empty list.
  - The rules refuse an unknown class, a class that is not a `Throwable` and an empty name. The error names the setting, also as a codec error.
  - The JSON schema accepts the list and refuses a plain string.
  - The route form shows the list with commas and saves it back as a list.
- The configuration tests failed before the setting existed; the form test failed with `expected a list` until the form turned the field into a list.

### T-104 A failing transform is parked at once
- Class: `bridge.MessageErrorIT#aFailingTransformParksTheOriginalMessageAtOnceAndTheNextOneGetsThrough` and `#theDeadLetterPageShowsTheKind`; route `me-transform` with `transform: ${body.substring(5)}`, retrying forever, with a dead-letter queue.
- Expected: the bridge parks `abc` with no change, with `ombDeadLetterAttempts: 1`, `ombDeadLetterKind: message-error` and a reason that names the transform. `1234567` arrives as `67` within 10 s. The dead-letter page shows *Message error, not retried*.
- Before the change the route retried `abc` forever, so `1234567` never arrived.

### T-105 A file name SMB refuses is parked at once
- Class: `bridge.MessageErrorIT#aFileNameSmbRefusesIsParkedWithoutWaitingForRetries`; route `me-smb` with `file-name: $simple{header.name}`, 5 retries from 10 s.
- Expected: the bridge parks `bad:name.txt` after one attempt and writes `good-name.txt`, all within 10 s. The first retry alone waits 10 s.

### T-106 A message too large for the IBM MQ queue is parked at once
- Class: `bridge.MessageErrorIT#aMessageTooLargeForTheIbmMqQueueIsParkedAtOnce`; queue `DEV.OMB.ME.SMALL` with `MAXMSGL(1000)` (defined with `TestInfrastructure.runMqsc`), 5 retries from 10 s.
- Expected: the 2000-byte message is parked after one attempt with reason 2030; `small` arrives within 8 s.

### T-107 Own error classes, outages and routes without dead-letter queue
- Class: `bridge.MessageErrorIT#ownErrorClassesAreParkedAtOnceAndOtherFailuresStillRetried` and `#withoutDeadLetterQueueAMessageErrorIsRetriedAndTheLogSaysSo`.
- Expected:
  - With `dead-letter-immediately-on: [...ReliableRabbitSender$RabbitDeliveryException]`, the bridge parks a message to a missing queue after 1 attempt (`message-error`), within 10 s.
  - On a route without that setting, the bridge retries the same failure (3 attempts, `retries-exhausted`).
  - A route without dead-letter queue keeps the failing message in flight and retries it. It logs one time "the message itself causes this failure, so retrying will not help; give the route a dead-letter endpoint".

### T-108 A message too large for Service Bus is parked at once
- Class: `bridge.MessageErrorServiceBusIT`, emulator queue `sb.me.out` (added to `src/test/resources/servicebus/emulator-config.json`), 5 retries from 10 s.
- Expected: a 400 KB message is parked after one attempt (`message-error`) and `small` arrives in `sb.me.out`.
- Before the change the large message was retried with 10 s delays, so nothing was parked within 8 s.

### T-109 Without branding settings the UI keeps its name
- Class: `ui.branding.BrandingTest#withoutSettingsTheUiKeepsItsNameAndColorsAndOnlyTheFooterShowsTheVersion`.
- Expected: title "Open Message Bridge", no logo, default favicon `/favicon.svg`, mode `auto`. There is no environment badge, footer text, links, "powered by" or welcome text. The footer shows the version. The theme style sheet sets no colors or fonts. There are no warnings.

### T-110 Colors become CSS variables; dark mode follows the system
- Class: `ui.branding.BrandingTest#colorsBecomeCssVariablesWithAReadableTextColorAndDarkOverrides`.
- Expected:
  - `--primary`, `--nav-bg` and `--bg` have the configured colors (lower case).
  - Button and navigation text become white on dark colors and black on light colors.
  - The dark block applies for `prefers-color-scheme: dark` (when not `data-theme=light`) and for `data-theme=dark`. It has `colors-dark.primary`. It keeps the light navigation colors, but not the light page background.
  - Without `colors-dark`, the dark block uses the light primary.
  - Mode `DARK` becomes `dark`. The bridge refuses mode `night` and names `omb.branding.mode`.

### T-111 Invalid colors, texts and links stop the start
- Class: `ui.branding.BrandingTest#invalidColorsTextsAndLinksAreRefused`.
- Expected: the bridge refuses these and names the setting:
  - A color that is not `#rrggbb`, also an attempt to inject CSS.
  - A title of more than 80 characters.
  - A font family with quotes or braces.
  - A `javascript:` link.
  - 4 footer links.
  - An environment label of more than 16 characters, and a badge color that is not correct.

### T-112 Footer, login text, environment badge and "powered by"
- Class: `ui.branding.BrandingTest#footerLoginTextEnvironmentBadgeAndPoweredBy`.
- Expected: footer text, links (https and mailto), and "powered by" on. With `show-version: false`, there is no version. The welcome text keeps its line break. The tab title is `[PROD] Overview · Open Message Bridge`. The badge color has white text. Without a color, the badge is gray.

### T-113 Files are read from the assets folder and get versioned URLs
- Class: `ui.branding.BrandingTest#filesAreReadFromTheAssetsFolderAndServedUnderVersionedUrls`.
- Expected:
  - Logo, favicon and custom CSS URLs are `/branding/assets/<file>?v=<12 hex digits>`.
  - The content types are `image/svg+xml`, `image/png`, `font/woff2` and `text/css;charset=UTF-8`.
  - The bridge does not serve other files in the folder or `../` names.
  - There are `@font-face` rules for weights 400 and 700, and `--font:"Inter", system-ui, ...`.
  - A changed logo gets a new URL.

### T-114 Bad files are refused; poor contrast is reported
- Class: `ui.branding.BrandingTest#badFilesAreRefusedAndPoorContrastIsReported` and `#contrastRatioMatchesWcag`.
- Expected: the bridge refuses these and names the setting: files without `assets-dir`, a missing folder, a missing file and `../logo.svg`. It also refuses a `.txt` logo, an `.svg` as custom CSS, a 600 KB logo (limit 512 KB) and an `.svg` as font.
- Gray on gray navigation and a dark page background start, but the bridge reports them with "4.5". It reports them one time, and not again under `colors-dark`.
- The contrast is 21:1 for black on white and 4.48:1 for `#777777` on white.

### T-115 Login page and pages after login carry the branding
- Class: `ui.branding.BrandingIT#loginPageAndPagesAfterLoginShowTheCustomerBranding`; full branding with a temporary assets folder, mode `dark`.
- Expected:
  - The login page has the tab title `[PROD] Log in · ACME Message Hub` and `<html lang="en" data-theme="dark">`.
  - It has the favicon, the theme and custom style sheet links, the logo, the title and the badge. The welcome text is escaped (`<b>` shows as text).
  - The overview shows only the logo in the navigation bar, and the title next to it is hidden. It shows the badge, and the footer with the escaped link and "Powered by Open Message Bridge".
  - `/branding/theme.css` has the colors and the font.

### T-116 Only configured files are served, also before login
- Class: `ui.branding.BrandingIT#onlyConfiguredFilesAreServedAndSvgCannotRunScripts`.
- Expected:
  - Without login, the bridge serves the SVG logo with `image/svg+xml`, `nosniff`, `Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; img-src data:; sandbox` and one day of caching.
  - It serves PNG, WOFF2 and CSS with their types.
  - A file in the folder that is not configured gives 404. An encoded `../` name gives a 4xx.

### T-117 Without branding the UI keeps its name and shows the version
- Class: `ui.WebUiIT#withoutBrandingTheUiKeepsItsNameAndShowsTheVersionInTheFooter`.
- Expected:
  - The login page has `Log in · Open Message Bridge`, `<html lang="en">` without `data-theme`, the heading "Open Message Bridge" and favicon `/favicon.svg`. It has no logo or badge.
  - The overview has the name in the navigation bar and a footer "Version <version> (<short commit>)". The version comes from `build-info.properties`, and the commit from `git.properties`. There is no "Powered by".
  - The bridge serves `/favicon.svg` and `/branding/theme.css`.
  - `/actuator/info` shows `build.version` and `git.commit.id` (the short commit).
- Failed on `main` before the change (no favicon, no footer). The commit was added with the release process: the test did not start before (no `GitProperties` bean).

### T-119 An optional logo in the footer
- Class: `ui.branding.BrandingTest#theFooterCanShowALogoWithAltTextAndLink` and, in the page, `ui.branding.BrandingIT#loginPageAndPagesAfterLoginShowTheCustomerBranding`.
- Expected: `footer.logo` gets a versioned URL and is served; alt text and link are kept; without a logo nothing is shown. Refused with the setting named: a footer logo without `assets-dir`, without `logo-alt`, as a `.css` file, or with an `ftp://` link. In the page the logo follows the footer text as `<a class="footer-logo" href="https://group.example" rel="noopener"><img ... alt="Member of the Example Group" title="Member of the Example Group"></a>`.
- Did not compile before the implementation.

### T-120 Optional dark-mode logos for the navigation bar and the footer
- Class: `ui.branding.BrandingTest#darkModeLogosAreUsedInDarkModeAndFallBackToTheLightLogos`, `ui.branding.BrandingDarkLogoIT#inModeAutoTheBrowserPicksTheDarkLogosWhenTheSystemIsDark` and, for mode `dark`, `ui.branding.BrandingIT#loginPageAndPagesAfterLoginShowTheCustomerBranding`.
- Expected:
  - `logo-dark` and `footer.logo-dark` get versioned URLs, and the bridge serves them (SVG and PNG).
  - Mode `auto`: the light logo is the image, and the dark logo is a `<picture>` source with `media="(prefers-color-scheme: dark)"`. This applies on the login page, in the navigation bar and in the footer. Alt text and tooltip stay.
  - Mode `dark`: the dark logo is the image, without `<picture>`. A footer logo without `logo-dark` stays the light logo.
  - Mode `light`: the bridge never uses the dark logos.
  - Without dark logos, the bridge shows the light logos in each mode.
  - The bridge refuses these and names the setting: a dark logo without its light logo, and a dark logo without `assets-dir`. It also refuses a dark logo as a `.css` file, and a missing file.
- Did not compile before the implementation.

### T-121 The environment badge can have its own color in dark mode
- Class: `ui.branding.BrandingTest#theEnvironmentBadgeCanHaveItsOwnColorInDarkMode`.
- Expected:
  - `environment.color-dark` goes into the dark block (system setting and `data-theme=dark`) with a readable text color (black on `#ffb4ab`). `environment.color` stays in `:root`.
  - Without `color-dark`, the bridge writes no dark block, so the light badge color applies.
  - `color-dark` alone keeps the gray badge in light mode.
  - The bridge refuses `red` and names `omb.branding.environment.color-dark`.
- Did not compile before the implementation.

### T-118 Helm chart: branding settings and files
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_branding_settings_become_omb_branding_and_files_come_from_a_configmap`.
- Expected:
  - By default, there is no `branding.yml` and no `branding` volume.
  - With `branding.settings` and `branding.existingConfigMap`, the ConfigMap has `branding.yml` with `omb.branding` and `assets-dir: /branding`. `SPRING_CONFIG_ADDITIONAL_LOCATION` loads it.
  - The chart mounts the given ConfigMap read-only at `/branding`.
- Failed before the chart change.

### T-124 Several claims and several roles or groups per bridge role
- Class: `ui.OidcRoleMapperTest#readsSeveralClaimsAndSeveralGroupsPerRole`.
- Expected:
  - With `roles-claims: [roles, groups]`, a viewer value in `roles` and an operator group in `groups` give the two roles.
  - A distinguished name with commas matches as one value.
  - Two configured values give admin and viewer.
  - Configured lists replace the default names. Thus `omb-viewer`, `omb-operator` and `omb-admin` give nothing.
  - There is no case folding and no partial match.
  - The bridge combines the single settings and the lists. It reads a claim that is named twice one time.
- Did not compile before the implementation.

### T-125 Keycloak group paths are matched safely
- Class: `ui.OidcRoleMapperTest#matchesKeycloakGroupPathsSafely`.
- Expected: the configured name `omb-viewers` matches the top-level path `/omb-viewers`. `/IT/omb-operators` matches only its full path, not `omb-operators`. `/Partners/omb-admins` does not match `omb-admins`, and `/IT/omb-viewers` does not match `omb-viewers`.

### T-126 The Entra ID groups overage is recognized
- Class: `ui.OidcRoleMapperTest#recognizesTheEntraIdGroupsOverage`.
- Expected: `_claim_names` with `groups` is an overage when the bridge reads the `groups` claim. The bridge logs a warning. These are not an overage: a normal `groups` claim, an incorrect `_claim_names`, and a configuration that does not read groups.

### T-127 Helm chart: several claims and groups per role
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_web_ui_oidc_reads_several_claims_and_groups_per_role`.
- Expected: by default `OMB_UI_OIDC_ROLES_CLAIM` is `roles`, the single role variables are empty (the bridge's defaults apply) and no list variables are set. `rolesClaims`, `adminRoles`, `operatorRoles` and `viewerRoles` become indexed variables such as `OMB_UI_OIDC_ADMINROLES_0_`, so a distinguished name with commas stays one value.
- Failed before the chart change.

### T-128 Login through a Keycloak group
- Class: `ui.OidcLoginIT#userInAConfiguredGroupCanOperate` and `#userInAGroupOfTheSameNameElsewhereIsRefused`; test realm with a "Group Membership" mapper (claim `groups`, full path), bridge with `roles-claims: [roles, groups]` and `operator-roles: [omb-operator, /IT/omb-operators]`.
- Expected: `gus`, who has no realm role but is in `/IT/omb-operators`, sees the overview as operator with *Stop*; `pat`, only in `/Partners/omb-operators`, gets 403. `kate` (realm role) still logs in as operator.
### T-133 Dead-letter content is shown as text or hex
- Class: `deadletter.DeadLetterContentTest` (2 tests).
- Expected:
  - Printable: UTF-8 text with umlauts, tabs and line breaks, and an empty body.
  - Not printable: a PDF (the SMB store marks it as text), a NUL byte, UTF-8 that is not correct, and an escape character.
  - The hex dump has the offset, 16 bytes in two groups of 8, and the ASCII column. The last line has padding.
  - Pages show not more than 64 KB of text (never half a multi-byte character) and 4 KB as hex, and tell this.
  - Download names: the original SMB file name, with unsafe characters and leading dots replaced (`..\x"y.pdf` becomes `___x_y.pdf`). An id with an extension stays as it is. Other ids get `.txt` or `.bin`.
- Did not compile before the implementation.

### T-134 Hex view and download on the dead-letter page
- Class: `deadletter.DeadLetterContentIT` (2 tests); route with an SMB dead-letter directory holding a 14-byte PDF and a JSON file.
- Expected:
  - The page shows "Binary content (14 bytes), shown as hex" with the hex line and `|%PDF-1.7......|`. It shows the JSON as escaped text. Each message has a download link.
  - A download by an operator gives exactly the PDF bytes as `application/octet-stream`, `attachment; filename="invoice-7.pdf"`, `nosniff` and `no-store`. The audit log has `dead-letter.download` with user, route and id.
  - A viewer gets 403, an unknown id 404, and an encoded `../` id 4xx.

### T-135 Endpoints on a switched-off default connection are refused
- Class: `config.ConfigRulesTest#endpointsOnASwitchedOffDefaultConnectionAreRefused`.
- Expected:
  - With the two default connections on, a configuration with three routes passes. The routes are SMB only, on the default RabbitMQ connection, and from a named RabbitMQ connection to the default IBM MQ connection.
  - With `omb.rabbitmq.enabled=false` and `omb.ibmmq.enabled=false`, `check` and `checkDefaultConnections` report exactly `omb.routes[1].source` (default RabbitMQ) and `omb.routes[2].target` (default IBM MQ). Each error names the setting and where to define a named connection. SMB endpoints and the named connection pass.
  - With IBM MQ on again, only the RabbitMQ error remains.
  - Without the settings, the two default connections are on.
- Did not compile before the implementation.

### T-136 An SMB-only bridge is ready and moves files without brokers
- Class: `bridge.SmbOnlyIT#anSmbOnlyBridgeIsReadyAndMovesFilesWithoutBrokers`; PostgreSQL and Samba only, both default connections switched off and pointed at a closed port.
- Expected: `/actuator/health/readiness` gives 200 `UP` with `db` and without `rabbit` or `jms`. There is no `ibmMqConnectionFactory` bean. A file in `smbonly-in` arrives with no change in `smbonly-out`. The editor shows the two default connections as `switched off (omb.<system>.enabled=false)`.
- Failed before the implementation: the start stopped with "Health contributor 'jms' defined in 'management.endpoint.health.group.readiness.include' does not exist" (checked again by restoring the old `application.yml`).

### T-137 A route on a switched-off default connection stops the start
- Class: `bridge.SmbOnlyIT#aRouteOnASwitchedOffDefaultConnectionStopsTheStart`.
- Expected: the bridge starts from configuration files with a RabbitMQ to IBM MQ route on the default connections, and the two connections are off. The bridge does not start. The cause names `omb.routes[0].source` (RabbitMQ) and `omb.routes[0].target` (IBM MQ).

### T-138 Helm chart: default connections can be switched off
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_default_rabbitmq_and_ibmmq_connections_can_be_switched_off`.
- Expected: by default `OMB_RABBITMQ_ENABLED` and `OMB_IBMMQ_ENABLED` are `true` and the host, queue manager and password variables are set. With `rabbitmq.enabled=false` and `ibmmq.enabled=false` both are `false`, and none of `RABBITMQ_HOST`, `RABBITMQ_PORT`, `RABBITMQ_USER`, `RABBITMQ_PASSWORD`, `OMB_RABBITMQ_TLS_*`, `IBMMQ_QMGR`, `IBMMQ_CHANNEL`, `IBMMQ_CONN_NAME`, `IBMMQ_USER`, `IBMMQ_PASSWORD`, `OMB_IBMMQ_TLS_*` is set; `OMB_DB_PASSWORD` stays.
### T-170 Helm chart: built-in PostgreSQL with CloudNativePG
- Script: `deploy/helm/omb/tests/test_postgresql.py` (14 tests), run with the other chart tests (`python3 -m unittest discover -s deploy/helm/omb/tests`, needs `helm`). Renders with `--api-versions postgresql.cnpg.io/v1/Cluster` (and `barmancloud.cnpg.io/v1/ObjectStore` for backups) as if the operator were installed.
- Expected, default (off): no `Cluster`, `ScheduledBackup` or `PodMonitor`. `OMB_DB_URL`, `OMB_DB_USER` and `OMB_DB_PASSWORD` come from `database.*` and the Secret, as before.
- Expected with `postgresql.enabled=true`:
  - A `Cluster` `omb-db`: 1 instance, `initdb` database and owner `omb`, 5Gi, default image of the operator. It has the annotation `helm.sh/resource-policy: keep` (not with `keepOnUninstall=false`).
  - Instances, image, storage size and class, resources and `postgresql.conf` parameters come from the values.
  - With more than one instance, `synchronous` is `{method: any, number: 1, dataDurability: required}`. You can set `preferred` or off. It is never set with 1 instance.
  - The bridge uses `jdbc:postgresql://omb-db-rw:5432/omb?sslmode=verify-full&sslrootcert=/etc/omb/postgresql/ca.crt`, also when `database.url` is set. User and password come from Secret `omb-db-app`.
  - The chart mounts only `ca.crt` of Secret `omb-db-ca`, read-only at `/etc/omb/postgresql` (mode 0440).
  - The created Secret has no `OMB_DB_PASSWORD`.
  - The chart refuses: no operator ("postgresql.enabled needs the CloudNativePG operator"), `instances=0`, and backup without the Barman Cloud plugin. It also refuses a recovery whose backup writes into the archive that it restores from (same object store and server name).
  - `backup.objectStore` adds the Barman Cloud plugin as WAL archiver (server name = cluster name). It also adds a `ScheduledBackup` (`0 0 2 * * *`, `immediate`, method `plugin`).
  - `recovery.objectStore` starts with `recovery` from external cluster `backup`. It creates database and owner `omb` again.
  - `podMonitor.enabled` adds a `PodMonitor` on port `metrics` of the instances.
- First run before the implementation: 12 of 13 tests failed. Only "off by default" passed. The synchronous replication test came after the live run below showed the warning of the operator. It failed before its implementation.

### T-171 to T-175 Built-in PostgreSQL end-to-end in kind
- Script: `e2e/kind-e2e-postgresql.sh`. It uses the same kind cluster and infrastructure as T-26, without the external PostgreSQL. It installs the CloudNativePG operator chart. Then it installs the bridge chart with `e2e/values-e2e.yaml` and `postgresql.enabled=true`.
- T-171: the chart creates the database, and the bridge pod becomes ready. Each database connection of user `omb` uses TLS (`pg_stat_ssl`). The Secret of the bridge has no `OMB_DB_PASSWORD`.
- T-172: a RabbitMQ message with id `pg-1` becomes the file `inbox/e2e-pg-1.txt`. Its id is in `CAMEL_MESSAGEPROCESSED` of `omb-db`. When the test sends the same id again, the bridge consumes it, but does not write it.
- T-173: `helm uninstall` keeps the `Cluster`; after a new install the stored ids are still there and `pg-1` is still dropped as a duplicate.
- T-174: with `postgresql.instances=3`, a standby is synchronous (`pg_stat_replication.sync_state` `quorum`). The test deletes the primary pod while it publishes 20 messages. Another instance becomes primary. The bridge writes all 20 files, `e2e.in` is empty at the end, and the bridge is ready again.
- T-175: the rendered chart with 3 instances is accepted by the API server with the operator's CRDs (`kubectl apply --dry-run=server`).
- Run in the cloud build environment with operator 1.31.0 built from source and `PG_IMAGE=omb-e2e/postgresql:18.7`. `e2e/postgresql/Dockerfile` is the official image with the postgres user moved to UID 26. The build environment cannot download images from ghcr.io.
- First run: the official `postgres` image failed in `initdb` with the message `could not look up effective user ID 26`. This is the cause for the own image.
- Found in T-174: the bridge did not store the id of `failover-1`. This change did not cause it. The same occurs with an external database that fails over.
  - The bridge had written the file and acknowledged the RabbitMQ message when the primary stopped. The bridge log shows `FATAL: terminating connection due to administrator command` from the `add` of the idempotent repository.
  - The message is not lost and not delivered twice. But the bridge does not see a later message with the same id as a duplicate.
- Screenshots in the project files under `omb/built-in-postgresql/`.
- Not run live: backups and recovery with the Barman Cloud plugin. Its image and an S3 store were not available. Only the render tests of T-170 cover them.

### T-176 The image's Java runtime has every module the jar needs
- Class: `dev.ImageJavaModulesIT` (integration test: runs after `mvn package`, on the packaged jar).
- Steps: unpack `target/omb-<version>.jar`, run `jdeps --ignore-missing-deps --print-module-deps --multi-release 21 --recursive` of the JDK running the tests over `BOOT-INF/classes` with `BOOT-INF/lib/*`, read `ARG JAVA_MODULES` from the `Dockerfile`.
- Expected: the list contains each module that jdeps names. Today these are `java.base`, `java.compiler`, `java.desktop`, `java.instrument`, `java.net.http`, `java.prefs`, `java.rmi`, `java.scripting`, `java.security.jgss`, `java.security.sasl`, `java.sql.rowset`, `java.xml.crypto`, `jdk.httpserver`, `jdk.jfr`, `jdk.management` and `jdk.unsupported`.
- The list also contains the modules that the JVM loads only at runtime: `jdk.charsets` (IBM MQ code pages), `jdk.crypto.ec` (elliptic-curve TLS) and `jdk.localedata`. Also `jdk.naming.dns`, `jdk.security.auth`, `jdk.security.jgss` and `jdk.zipfs`.
- First run before the implementation: failed ("Dockerfile has ARG JAVA_MODULES").

### T-177 Helm chart: OpenShift's restricted-v2 security context constraint
- Script: `deploy/helm/omb/tests/test_openshift.py` (5 tests), run with the other chart tests.
- Expected:
  - By default, the pod runs as `65532:65532` with fsGroup `65532`, `runAsNonRoot` and seccomp `RuntimeDefault`.
  - With the API `security.openshift.io/v1` (`--api-versions`) or `openshift=true`, the pod security context has only `runAsNonRoot` and seccomp. Thus OpenShift sets user, group and fsGroup.
  - `openshift=false` keeps the ids, also on OpenShift.
  - The container keeps no privilege escalation, a read-only root filesystem and all capabilities dropped.
  - The chart keeps an own `podSecurityContext.runAsUser`.
- First run before the implementation: 3 of 5 failed (the ids were 10001 and never left out).

### T-178 The health probe for container health checks
- Class: `tools.HealthProbeTest` (5 tests), against a local `com.sun.net.httpserver.HttpServer`.
- Expected: HTTP 200 gives exit code 0. 503 gives 1 with the status on stderr. A port that does not answer gives 1. An endpoint that answers after 10 s gives 1 within 3 s (timeout 1 s). Without argument, the probe checks `http://127.0.0.1:8081/actuator/health/liveness`. With an argument, it checks that URI.
- Did not compile before the implementation.

### T-179 Ansible role omb_rhel: Quadlet units and lint
- Script: `deploy/ansible/tests/test_omb_rhel.py` (11 tests), renders the role's templates with Jinja2 and the role's defaults; `python3 -m unittest discover -s deploy/ansible/tests`.
- Expected:
  - The collection version (`galaxy.yml`) and `omb_version` are equal to the version in `pom.xml`.
  - `omb.container` runs the pinned image with `ReadOnly=true`, `DropCapability=ALL` and `NoNewPrivileges=true`. The configuration is mounted `:ro,Z`. The management port is published on `127.0.0.1` only.
  - Passwords show only as `Secret=omb-<name>,type=env,target=<NAME>` lines, never as values.
  - The health check is the probe of T-178 in exec form (`HealthCmd=["java",...]`), because the image has no `/bin/sh`. It has `HealthOnFailure=kill`, `Notify=healthy` and `AutoUpdate=registry`.
  - With `omb_database: container`, the bridge requires `omb-postgres.service` and uses `omb-postgres:5432`. The database is not published, runs read-only and has a `pg_isready` health check.
  - The backup timer runs daily with `Persistent=true`. The service deletes dumps older than `omb_postgres_backup_days`.
  - `omb_auto_update: false` leaves out `AutoUpdate`.
  - `ansible-lint` with the production profile passes. The test skips this when `ansible-lint` is not installed.
- First run before the implementation: all failed (no role). The exec form was added after the live test (T-180) showed the plain string failing.

### T-180 to T-186 RHEL 9 with Podman Quadlet, end to end
- Script: `e2e/rhel-quadlet-e2e.sh`.
  - Target host: a systemd container with Podman 5.4 (`e2e/rhel/Dockerfile`, Ubuntu 25.10, because RHEL packages need a subscription). The images are loaded into its Podman.
  - A RabbitMQ test broker runs as its own Quadlet unit.
  - The test applies the role with `omb_database: container`, a RabbitMQ route `rhel.in` -> `rhel.out` with an upper-case transform, and `RABBITMQ_PASSWORD` as Podman secret.
- T-180: the playbook passes; `omb-postgres.service` and `omb.service` are active, the bridge is `healthy` and its readiness is `UP`.
- T-181: a second run reports `changed=0`.
- T-182: a message `hello from quadlet` with id `rhel-1` arrives in `rhel.out` as `HELLO FROM QUADLET`; the id is stored in `camel_messageprocessed` of `omb-postgres`.
- T-183: the bridge runs as user 65532, read-only, without capabilities and with no-new-privileges. Port 8081 is bound to `127.0.0.1`. The two passwords are not in the unit files of the role, in `/etc/omb` or in `podman inspect`. The image has no shell.
- T-184: after `systemctl restart omb`, the bridge drops the same id `rhel-1` as a duplicate. `omb-postgres-backup.service` writes `/var/lib/omb/backup/omb-<time>.dump`. The backup timer and `podman-auto-update.timer` are enabled. The container has `io.containers.autoupdate=registry`.
- T-185: the test stops the JVM with SIGSTOP. The health check times out, Podman kills the container, and systemd starts it again (`NRestarts` increases). Then the container becomes healthy again.
- T-186: with a local registry as image source, the bridge runs and is healthy. The test pushes a broken image under the same tag (the JVM shows its version and exits). `podman auto-update` reports `rolled back`. The bridge runs the previous image and is active.
- Not covered (RHEL-specific): SELinux in enforcing mode, `dnf` and firewalld; see the manual checks.

### T-187 The Ansible collection carries the project's version
- Class: `dev.ReleaseScriptTest#theAnsibleCollectionCarriesTheSameVersion`, on a small project as T-139.
- Expected:
  - When `deploy/ansible/galaxy.yml` version and `omb_version` of the role `omb_rhel` are equal to the pom version, `check` passes.
  - A different galaxy version fails and names `deploy/ansible/galaxy.yml`. A different `omb_version` fails and names `roles/omb_rhel/defaults/main.yml`. `pr-check` also fails.
  - A second role (`omb_kubernetes`) with a different `omb_version` fails and names its file.
  - The script does not check projects without a collection (T-139 to T-142).
- First run before the implementation: failed (`check` passed with differing versions).

### T-188 The project and every distributed form are Apache 2.0
- Class: `dev.LicenseFilesTest`.
- Expected:
  - `LICENSE` has the full Apache License 2.0 text (terms, end of terms, appendix). `NOTICE` names Open Message Bridge with its copyright.
  - The `Dockerfile` copies the two files to `/licenses/` and sets the label `org.opencontainers.image.licenses="Apache-2.0"`. `.dockerignore` lets the two files into the build context.
  - The release workflow sets the same label.
  - `galaxy.yml` has `license: [Apache-2.0]`, and the collection has an identical copy of `LICENSE`.
  - `Chart.yaml` has `artifacthub.io/license: Apache-2.0`. The pom names `Apache-2.0`.
- First run before the implementation: failed (no `LICENSE`). The live image build then failed because `.dockerignore` kept `LICENSE` out of the build context; the test checks that too now.

### T-189 A folder in place of a configuration file stops the start
- Class: `config.ConfigLocationCheckTest` (6 tests).
- Expected:
  - A folder in `spring.config.additional-location` or `spring.config.location` stops the start. This applies with or without `file:`, and also through the variable `SPRING_CONFIG_ADDITIONALLOCATION`. The message names the folder, says "is a folder, not a file" and mentions `docker run -v`.
  - Files, locations that end in `/`, `optional:` and `classpath:` locations pass.
  - The check is registered in `META-INF/spring.factories` and stops a real `SpringApplication` start.
  - Spring Boot already stops the start for a missing file ("cannot be found").
- The test did not compile before the implementation. Found when a `docker run -v` of a file that did not exist on the host made Docker create an empty folder. Then the bridge started without users.

### T-190 The workflows pull no image from Docker Hub
- Class: `build.WorkflowRegistriesTest` (2 tests).
- Expected:
  - `ci.yml` and `release.yml` set `TRIVY_IMAGE` to `ghcr.io/aquasecurity/trivy@sha256:...` and never name `aquasec/trivy`.
  - A step "Pull Trivy" pulls it with a loop of five attempts and pauses, before the first `docker run` of Trivy.
  - The two workflows get `JDK_IMAGE` from the `ARG JDK_IMAGE` of the `Dockerfile` with the prefix `mirror.gcr.io/library/`. They give it to each `docker build`.
  - The release gives it to `build-push-action` as a build argument.
- Failed before the change (Trivy came from Docker Hub). Found when the 0.2.1 release failed at the Trivy pull with "connection reset by peer".

### T-191 The web UI is set up for htmx 4
- Class: `ui.HtmxSetupTest` (5 tests).
- Expected:
  - The pom uses htmx 4.
  - The `htmx-config` meta element of `layout.html` sets `includeIndicatorCSS: false`, `noSwap: [204,304,"4xx","5xx"]` and `defaultTimeout: 0`. It has no htmx 2 names (`includeIndicatorStyles`, `allowEval`, `allowScriptTags`).
  - `omb.js` listens to `htmx:after:settle`, not `htmx:afterSettle`.
  - No container element without its own request sets `hx-target`, `hx-swap`, `hx-trigger`, `hx-confirm` or `hx-include` without `:inherited`.
  - The configuration form sets `hx-target:inherited="#workspace"` and `hx-swap:inherited="outerHTML"`.
  - The eight Edit and Remove buttons with a `name` are `type="button"`. `omb.js` adds their name and value to the request in `htmx:config:request`.
- Before the migration, 4 of 4 tests failed. The fifth test came after the live check found two problems under htmx 4: Edit opened an empty "New route" form, and Remove gave 400. The fifth test failed before the `omb.js` fix.

### T-192 Ansible role omb_kubernetes: Helm values and tasks
- Script: `deploy/ansible/tests/test_omb_kubernetes.py` (9 tests), renders `templates/helm-values.yml.j2` with the role's defaults and reads `tasks/main.yml`; runs with the other role tests.
- Expected:
  - `omb_version` is equal to the pom version and becomes `image.tag`. The chart is `oci://ghcr.io/tokitaari/charts/omb`. `omb_config` becomes `config`.
  - The test sets passwords for RabbitMQ, IBM MQ, the database, the migration user, OIDC and an SMB share. The values name only `existingSecret: omb-credentials` and `extraEnv: [OMB_SMB_NAS_PASSWORD]`, and contain no password. The keys that the chart reads itself are not repeated.
  - The credentials checksum is the pod annotation `omb.tokitaari.io/credentials-checksum`.
  - `external` sets `database.url`/`username` and `postgresql.enabled: false`. `cloudnativepg` sets `postgresql.enabled: true` without `database`.
  - Each derived key exists in the `values.yaml` of the chart.
  - Each task that handles the credentials has `no_log`.
  - The Helm task installs `{{ omb_chart }}` in version `{{ omb_version }}` with `wait` and `atomic`.
- First run before the implementation: all 9 failed (no role).

### T-193 to T-198 Kubernetes with the Ansible role, end to end
- Script: `e2e/kind-e2e-ansible.sh`, kind cluster `omb-e2e`.
  - A local registry (`registry:3`) on `localhost:5001` replaces ghcr.io.
  - RabbitMQ and PostgreSQL come from `e2e/infra.yaml` in the namespace `omb-infra`.
  - The bridge runs in `omb-ansible` with a RabbitMQ route `k8s.in` -> `k8s.out` (upper case). IBM MQ is off.
- T-193: `helm package` and `dev/publish-chart.sh` push the chart and show `localhost:5001/charts/omb@sha256:...`. The role installs it from there. The release `omb-<version>` is `deployed`, and the pod is ready. The Secret `omb-credentials` has exactly `OMB_DB_PASSWORD` and `RABBITMQ_PASSWORD`. `helm get values -a` shows no password.
- T-194: a second run reports `changed=0` and makes no new revision.
- T-195: a message `hello from ansible` arrives in `k8s.out` as `HELLO FROM ANSIBLE`.
- T-196: adding `OMB_TEST_TOKEN` to `omb_secrets` replaces the pod; the new pod gets `OMB_TEST_TOKEN` from the Secret.
- T-197: a run with an image tag that does not exist fails after `omb_kubernetes_wait_timeout` (90 s). The last revision of Helm is `deployed`, "Rollback to <previous>". The deployment runs `omb:<version>` again and is ready.
- T-198: `omb_kubernetes_state=absent` removes the release and the Secret and keeps the namespace.
- Not covered: pushing to ghcr.io and the cosign signature of the chart (they need the release workflow's identity); see the manual checks.

### T-199 The Argo CD example installs the released chart
- Script: `deploy/helm/omb/tests/test_gitops_examples.py` (class `ArgoCdExampleTest`, 3 tests), run with the chart tests.
- Expected:
  - `deploy/gitops/argocd/application.yaml` is an Argo CD `Application` for chart `omb` from `ghcr.io/tokitaari/charts`, the repository that the release workflow pushes to. Its `targetRevision` is equal to the chart version.
  - `repository.yaml` is a repository Secret of type `helm` for the same URL with `enableOCI: "true"`.
  - The `valuesObject` of the example uses `existingSecret: omb-credentials` and has no password values. With the chart, it renders into ConfigMap, Deployment, NetworkPolicy and Service (no chart Secret).


### T-200 RHEL role on Rocky Linux 9: dnf and firewalld
- Script: `e2e/rhel-quadlet-e2e.sh` with `HOST_IMAGE=omb-e2e/rocky9`.
  - `e2e/rhel/Dockerfile.rocky9`: Rocky Linux 9 with systemd, dnf, firewalld enabled, and Podman with `container-selinux` from AppStream.
  - The test runs directly after T-180 when the target host has `/etc/redhat-release`. T-180 to T-186 also run on Rocky.
- Expected: the dnf task of the role runs (`ok`, packages present), and `podman` and `container-selinux` are installed. firewalld runs. `8080/tcp` is open at runtime and permanently. The management port `8081/tcp` is not open.
- First run: passed together with T-180 to T-186 on Rocky Linux 9.9.


### T-203 SELinux enforcing on a RHEL 9 host: containers confined, no denials
- Script: `e2e/rhel-quadlet-e2e.sh` with `TARGET=local`. Run it as root on a RHEL 9, Rocky Linux 9 or AlmaLinux 9 VM. The steps are in `docs/testing/rhel-vm.md`. T-180 to T-186 and T-200 run first on the same machine. In this mode, the script applies the role to localhost, downloads the published images and builds the broken image of T-186 with `podman build`.
- Expected: `getenforce` shows `Enforcing`. `omb` and `omb-postgres` have the process label `container_t` (also in `ps -eZ`). The volume `omb-postgres` and the configuration folder at `/config` (`/etc/omb`, mounted with `:Z`) have the label `container_file_t`. `ausearch -m AVC,USER_AVC,SELINUX_ERR -ts <start of the test>` finds no records.
- First runs: In a Rocky Linux 9.9 container in this mode, all checks to T-186 passed. T-203 failed, as necessary ("SELinux is Disabled"). In an emulated Rocky Linux 9.9 VM (QEMU without KVM, `Enforcing`), the SELinux commands gave the correct labels. `ausearch` accepted the start time (date and time as two arguments). With the `dontaudit` rules off, `ausearch` found denials. On 2026-12-15, the full test passed on a CIS Level 2 Rocky Linux 9.9 VM in UTM with release 0.3.4 (refer to the manual checks).

### T-204 The kickstart file of the CIS Level 2 test VM
- Script: `e2e/rhel/tests/test_kickstart.py` (class `RockyCisKickstartTest`, 16 tests, and class `GuideBootOptionTest`, 2 tests). Run it with `python3 -m unittest discover -s e2e/rhel/tests`. It needs pykickstart.
- Expected for the kickstart file `e2e/rhel/rocky9-cis-l2.ks`:
  - It is a valid RHEL 9 kickstart file. SELinux is enforcing. Firewalld is on and allows SSH.
  - It does not use the OpenSCAP add-on. It installs `openscap-scanner` and `scap-security-guide`. Its `%post` script applies `xccdf_org.ssgproject.content_profile_cis` from `ssg-rl9-ds.xml` with `oscap xccdf eval --remediate`.
  - `/home`, `/tmp`, `/var`, `/var/tmp`, `/var/log` and `/var/log/audit` are separate logical volumes with the CIS mount options. `/boot` has `nodev,nosuid,noexec`.
  - `/var/log/audit` has 10 GB or more, because CIS Level 2 halts the system when the audit log is full. `/var` has 10 GB or more and gets the free space.
  - The file contains no root password, no user and no boot loader password.
  - The packages come from `dl.rockylinux.org` (BaseOS and AppStream of Rocky Linux 9). `git-core`, `python3.12` and `python3.12-pip` are installed.
  - The installed system boots with `console=tty0`.
  - After the remediation, `%post` masks `bluetooth.service`, `systemd-journal-remote.socket` and `rsyslog.service`. journald is the only logging service.
  - `%post` adds a drop-in for `sshd-keygen@.service` that sets mode `0600` on each SSH host key. It writes `AllowGroups wheel` to `/etc/ssh/sshd_config.d/`.
  - `%post` sets the date of the last password change for each user that has a password but no date.
- Expected for the guide: the guide makes the installer user an administrator. The boot options in `docs/testing/rhel-vm.md` contain `console=tty0` and an `inst.ks=` URL whose path names the kickstart file in the repository. On ARM64 VMs, Linux uses the serial port by default, and without `console=tty0` the UTM window stays blank.
- History of the test:
  - First run: the test failed before the kickstart file existed (8 errors), and passed after.
  - The tests for `/boot` and the audit log size failed first and passed after the change.
  - `ksvalidator -v RHEL9` of pykickstart 3.32.15 (the version of Rocky Linux 9.9) also accepts the file.
  - In the first UTM run (0.3.3), the window stayed blank after Ctrl-X until `console=tty0` was in the boot options. A mistyped URL (without `e2e/`) gave `404`. The tests for `console=tty0` in the guide and in the kickstart file failed first and passed after the fix.
  - Then the installer stopped with "SCAP Security Guide not found on the system". The installer image of Rocky Linux has no SCAP Security Guide, so the OpenSCAP add-on cannot operate. The test for the `%post` remediation failed first and passed after the change.
  - In a Rocky Linux 9.9 container, the `%post` script ran (`oscap` exit code 2, as expected).
  - The 0.3.4 VM run: all 10 checks passed, and 9 CIS rules failed before and after the role. The 5 tests for the new `%post` lines failed first and passed after the change.
  - In a Rocky Linux 9.9 container with systemd, the new `%post` lines changed the 6 rules of the kickstart from fail to pass. See the manual checks.

### T-205 The role breaks no CIS Level 2 rule
- Scripts:
  - `e2e/rhel/tests/test_cis_compare.py` (class `CisCompareTest`, 5 tests).
  - `e2e/rhel/tests/test_cis_tailoring.py` (class `CisTailoringTest`, 5 tests).
  - `e2e/rhel/tests/test_cis_scan.py` (class `CisScanTest`, 3 tests): the function `cis_scan` of `e2e/rhel-quadlet-e2e.sh` with a fake `oscap`.
  - The end-to-end check is in `e2e/rhel-quadlet-e2e.sh` with `TARGET=local`, on a host with OpenSCAP and the SCAP Security Guide. `CIS_SCAN=1` makes them necessary.
- Expected:
  - `e2e/rhel/cis-compare.py` reads two OpenSCAP result files. It fails and names each rule that passed before and fails or gives an error after. A rule that failed before or was not applicable does not count. Files that it cannot read give exit code 2.
  - `e2e/rhel/cis-tailoring.xml` extends the CIS Level 2 Server profile of `ssg-rl9-ds.xml`. It only turns rules off, each with a reason in the comment before it. It waives these rules:
    - `sysctl_net_ipv4_ip_forward`: the Podman bridge network needs forwarding.
    - `file_permissions_ungroupowned`: the container image layers keep the groups of the images.
    - `ensure_root_password_configured` and `grub2_password`: the kickstart file contains no passwords. Each customer sets them in its own installation process.
  - The scan runs with the `PATH` of root, `/usr/sbin:/usr/bin`, not with the `PATH` of the user of `sudo`.
  - Exit code 2 of `oscap` (failed rules) is a result. Other exit codes stop the test.
  - The end-to-end test scans with the tailored profile `xccdf_omb_profile_cis_podman` before the role and after all checks. It writes `cis-results/before.xml`, `cis-results/after.xml` and `cis-results/after.html`. It passes when no rule is broken.
- First runs: the unit tests failed before the script and the tailoring file existed, and passed after. `oscap info` accepts the tailoring file. With it, the IPv4 forwarding rule is `notselected`. After the 0.3.4 VM run, the tests for the password waivers and for the `PATH` of the scan failed first and passed after the change. In the Rocky Linux 9.9 test container, the scan before and after the role passed (see the manual checks). Most CIS rules are not applicable in a container, so the full test needs the CIS VM.

### T-206 One command starts the VM test
- Script: `e2e/rhel/tests/test_vm_test_script.py` (class `VmTestScriptTest`, 8 tests). It runs `e2e/rhel-vm-test.sh` in a copy of the folder layout with fake `id`, `sudo`, `getent`, `chown`, `ansible-playbook` and a fake end-to-end script.
- Expected:
  - When the user is not root, the script starts itself again with `sudo`.
  - As root, it uses the Ansible that the user of `sudo` installed with `python3.12 -m pip install ansible` (`~/.local/bin` first on `PATH`, `PYTHONUSERBASE=~/.local`). If there is none, it uses an `ansible-playbook` on the `PATH` of root.
  - When there is no Ansible, it stops with exit code 1 and shows the install command.
  - It runs `e2e/rhel-quadlet-e2e.sh` with `TARGET=local` and `CIS_SCAN=1` and writes the output to `e2e-cis.log`. It gives `e2e-cis.log` and `cis-results` to `SUDO_USER`. It returns the exit code of the end-to-end test.
  - `docs/testing/rhel-vm.md` installs Ansible without `sudo` and uses `sudo e2e/rhel-vm-test.sh`. It checks each CIS mount with its own `findmnt` command.
- First run: failed before the script existed, then the guide tests failed until procedure 2 used the script, then all passed. Cause: in the first UTM run (0.3.3), procedure 2 had three problems. `findmnt` with five paths printed nothing (with more than one path, `findmnt` reads them as source and target). The Ansible installation with `sudo` did not operate. The end-to-end test started in container mode ("build omb-e2e/systemd-podman first"), because it did not get `TARGET=local`. The product owner decided to install Ansible as the user with `python3.12 -m pip install ansible` (no virtual environment). Root can use this installation with `PYTHONUSERBASE`.

### T-207 The role audits the setuid programs that Podman installs
- Script: `deploy/ansible/tests/test_omb_rhel.py` (`test_audit_rules_for_the_setuid_programs_that_podman_installs`, `test_audit_rules_only_where_auditd_is_configured`), run with the role tests. The CIS check of T-205 on the CIS Level 2 VM is the end-to-end check.
- Expected: `omb_audit_privileged_commands` contains `/usr/bin/fusermount3`. `omb-privileged.rules.j2` writes `-a always,exit -F path=<program> -F perm=x -F auid>=1000 -F auid!=unset -F key=privileged` for each program that exists. The task writes `/etc/audit/rules.d/omb-privileged.rules` (mode `0600`) only when `/etc/audit/rules.d` exists, and notifies the handler `Load the audit rules` (`augenrules --load`, only when `auditd` runs).
- Cause: in the first CIS Level 2 VM run, `audit_rules_privileged_commands` passed before the role and failed after it. Podman pulls in `fuse3`. This package installs the setuid program `/usr/bin/fusermount3` without an audit rule. `find / -xdev -perm /6000` before and after `dnf install podman` in Rocky Linux 9.9 shows only this file.
- First run: both tests failed before the template and the task existed, and passed after. `ansible-lint` (production profile) passes.

### T-201 The Argo CD root application applies the examples from Git
- Script: `deploy/helm/omb/tests/test_gitops_examples.py` (class `ArgoCdRootApplicationTest`, 3 tests), run with the chart tests.
- Expected:
  - `deploy/gitops/argocd/root-application.yaml` is an Argo CD `Application` in the namespace `argocd`.
  - It has a Git source: `repoURL` that ends in `.git`, `path`, `targetRevision`, and no `chart`.
  - The destination namespace is `argocd`. The automated sync has `prune` and `selfHeal`.
  - `application.yaml` and `repository.yaml` name the namespace `argocd`. Thus the root application can apply them with no change.
- First run: failed before `root-application.yaml` existed (3 errors), passed after.

### T-202 The chart push is tried again when the registry refuses it
- Class: `dev.PublishChartScriptTest` (3 tests). A fake `helm` is first on the PATH and counts its calls. It fails a given number of pushes with the error that ghcr.io gave in the first release run of 0.3.1 (`failed to perform "Tag" on destination: sha256:...: not found`). `OMB_PUSH_RETRY_DELAY=0` keeps the tests fast.
- Expected:
  - Two failures, then success: `dev/publish-chart.sh` exits 0 and shows `ghcr.io/tokitaari/charts/omb@<digest>` on stdout. The fake helm ran 3 times. The stderr output shows the error of helm and "attempt 1 of 5", "attempt 2 of 5".
  - Failure each time: exit 1 after 5 calls, nothing on stdout, "ERROR: helm push failed 5 times".
  - Immediate success: one call.
- First run: 2 of 3 failed before the retry existed (exit 1 after the first call), all 3 passed after. The same script with a failing fake helm also retried and succeeded under bash 3.2.57 (`mirror.gcr.io/library/bash:3.2`).

### T-208 to T-211 Load-test checker (unit tests)
- Script: `dev/loadtest/tests/test_checker.py` (17 tests), run with `python3 -m unittest discover -s dev/loadtest/tests`. No containers.
- T-208 Test messages: a message made by `checker.make_payload` gives back run, pair, sequence number, send time and size with `parse_payload`, and is intact. A changed byte or a cut body makes it not intact. A file without the `OMB-LOADTEST` line is not a test message. The body is printable ASCII in lines of 100 characters (IBM MQ MQSTR keeps it unchanged).
- T-209 Analysis per pair: all messages in order give no loss, no duplicates and no order errors, and the latencies. A missing number is lost. Each extra copy is one duplicate. A late copy of an older message is a duplicate, not an order error. Arrival order 1, 3, 2, 4 gives one order error (2). The order comes from the arrival time, not from the list order. A damaged copy does not count as delivered. A number that was not sent is reported as unexpected.
- T-210 Latency percentiles: nearest rank; none for an empty list.
- T-211 Traffic plan: sorted send times in the duration and a Poisson stream near the base rate. There is one burst of the given size at each burst time (not at the start). With `burst_every_s` 0, there are no bursts. Message sizes are 200 bytes to 200 KB, with more than 0.5 % over 50 KB.
- First run: all 17 failed before `checker.py` had the functions (errors), and passed after.

### T-215 Listing Service Bus dead letters does not keep memory
- Class: `deadletter.ServiceBusDeadLetterStoreMemoryIT` (Service Bus emulator).
  - The test sends 2 messages to the queue `sb.dlq`.
  - A `ServiceBusDeadLetterStore` on this queue lists the dead letters 20 times to warm up. Then it lists them 300 times more, 10 ms apart. When the emulator throttles, the store tries the list again after 10 s.
  - Before and after the 300 lists, the test runs the garbage collector three times and measures the heap in use.
  - At the end, the test removes its 2 messages.
- Expected: the heap grows by less than 10 MiB. The first and the last list show the 2 messages, and the dead letters that other tests left. The store keeps one open receiver for the list and closes it in `close()`. `DeadLetterService` closes the stores of a configuration that it replaces, and all stores at shutdown.
- First run: the test failed before the fix. The heap grew by 67,736,032 bytes, because each list made a new client with its own AMQP connection, and these stayed in memory. The test passed after the fix. The 300 lists then took 2.8 s, not 47 s.

### T-216 SMB endpoints read the directory from the server at each poll
- Classes: `bridge.SmbSourceUriTest` (2 tests: `usesTheSmbClientSettingsOfTheBridge`, `theSmbClientSettingsSwitchOffDirectoryLeasesAndKeepTheCamelTimeouts`) and `bridge.SmbDirectoryListingIT` (2 tests, Samba container).
- Expected:
  - The URI of each SMB endpoint has `smbConfig=#ombSmbConfig`.
  - The bean `ombSmbConfig` switches off SMB 3 directory leases. It keeps the timeouts of Camel: connect 5 s, read, write and transact 60 s.
  - In a running bridge, the SMB source and target of a route use no directory leases. The test writes eight files, one after the other. Each file arrives in less than 6 s, and then the source directory is empty.
- Why: with a directory lease, the SMB client (smbj 0.15) keeps the listing of a directory in memory until the server breaks the lease. In the load test of 2026-12-17 with Samba 4.23, the routes got old listings. They waited the read-lock timeout (11 s) for files that they had already moved. They did not see new files for up to 13 minutes (T-212, T-214, T-217).
- First run: the unit tests did not compile before `SmbClientSettings` existed. Without the bean and the URI option, `SmbDirectoryListingIT#theSourceAndTheTargetUseNoDirectoryLeases` failed (directory leases on for both endpoints); with them, all 4 tests passed. `SmbDirectoryListingIT#eachNewFileIsMovedSoonAfterTheFilesBeforeIt` passed also before the fix: the old listings need the load of T-217.

### T-218 A Service Bus message received during a stop goes back at once
- Classes: `bridge.ServiceBusStopReleaseIT` (2 tests, Service Bus emulator, queues `sb.stop` and `sb.stop.session` with a lock of 60 s) and `bridge.ServiceBusBridgeIT#serviceBusSourcesUseTheReleasingComponent`.
- Test: a Camel route with `ReleasingServiceBusComponent` reads the queue, one message at a time. The test sends `first` and `second`. While the route works on `first` (4 s), the test stops the route. Then a plain receiver reads the queue for up to 30 s. The second test does the same with sessions (session `s1`).
- Expected: the bridge routes and completes only `first`. `second` is available again less than 10 s after the stop (its lock is 60 s). `first` does not come again. In the bridge, the component `azure-servicebus` is a `ReleasingServiceBusComponent`, and all Service Bus sources use its consumer.
- First run: with the original component of Camel, the test without sessions failed. `second` was not available within 30 s after the stop.
- With `ReleasingServiceBusComponent`, the two tests pass. The log shows "Gave back Service Bus message ... it arrived while the route stops".
- The test with sessions also passed with the original component. When the client closes, the session lock is released, so the message comes back immediately. This is why the README recommends sessions for a strict order.

### T-219 An SMB source moves a delivered file to the folder of the day
- Classes: `bridge.SmbSourceUriTest` (`movesDeliveredFilesToAFolderForEachDay`, `deletesDeliveredFilesWithAfterReadDelete`), `bridge.DoneRetentionIT#aDeliveredFileGoesToTheFolderOfTheDay`, `bridge.SmbToRabbitMqBridgeIT` (T-17), `deadletter.DeadLetterResendIT` (T-37).
- Expected: the URI of an SMB source has `move=.done/${date:now:yyyy-MM-dd}/${file:name}`; with `after-read: delete` it has `delete=true` and no `move`. In a running bridge, a delivered file is in `<directory>/.done/<today>` and not in `<directory>` or directly in `.done`.
- Why: in the long soak test of 0.3.6 (2026-12-17), the time for a burst grew from 42 s to 88 s in 4.3 hours. Samba 4.23 needs 71 ms to move a file into a folder with 26,800 files and 2 ms for an empty folder (`smbclient`, 200 files). A local `mv` takes 0.7 ms.
- First run: the tests were written before the implementation; the unit tests did not compile before. All passed after the implementation.

### T-220 done-retention in the configuration
- Classes: `config.BridgeRouteValidationTest#doneRetentionAppliesOnlyToSmbSourcesThatMoveFiles`, `config.ConfigCodecTest#readsAndWritesTheDoneRetentionOfAnSmbSource`, `configstore.DraftEditorTest#editsTheDoneRetentionOfAnSmbSource`, `config.ConfigSchemaTest` (the schema lists `done-retention`).
- Expected: an SMB source accepts `done-retention: 30d`; absent means null. Refused: with `after-read: delete`, on other endpoint types, on a target or a dead-letter endpoint, and below `1d`. YAML with `done-retention: 30d` reads and writes back unchanged. The route form keeps the field for an SMB source and drops it for a RabbitMQ target.
- First run: did not compile before `EndpointDefinition#doneRetention` existed; passed after.

### T-221 The bridge deletes old moved files
- Class: `bridge.DoneRetentionIT` (Samba container, PostgreSQL), test `deletesDayFoldersAndLooseFilesOlderThanTheRetention` and `theBridgeRunsTheRetentionOnASchedule`.
- Setup: route `done-retention` (SMB `dr-in`, `done-retention: 7d`) and route `done-keep` (SMB `dk-in`, no retention). In `dr-in/.done`: folders `2026-01-02` (2 files), `2026-01-03` (1 file), `archive` (1 file), file `loose-old.txt` (changed 2025-12-01) and `loose-new.txt` (changed 2026-01-09). In `dk-in/.done/2025-01-01`: 1 file. A `DoneRetention` with the clock at 2026-01-10 12:00 UTC runs one time.
- Expected: 3 files deleted for `done-retention` only (the folder `2026-01-02` and `loose-old.txt`); `2026-01-03`, `archive` and `loose-new.txt` stay; `dk-in` is not changed. The audit log has `done.expire` for the route with "3 files" and "7d"; `omb.done.files.expired{route=done-retention}` is 3. A second run deletes nothing. The bridge has a `DoneRetention` bean.
- First run: written before the implementation (did not compile); all 3 tests passed after.

### T-129 Bearer tokens become users with roles and a readable name
- Class: `ui.ApiTokensTest#tokensBecomeUsersWithRolesAndAReadableName`.
- Expected:
  - The name for a Keycloak token comes from `preferred_username` (`service-account-omb-deploy`). The token gets `ROLE_ADMIN` from `realm_access.roles`. The bridge ignores other roles.
  - The name for an Entra ID token comes from `azp`. If there is none, it comes from `appid`, then `client_id`, then `sub`.
  - The bridge maps app roles in `roles`. A token without a role gets none.
- Did not compile before the implementation.

### T-130 The API with bearer tokens from Keycloak
- Class: `ui.ApiTokenIT` (5 tests).
  - Keycloak 26.4 with the realm `omb-api` (`src/test/resources/keycloak/omb-api-realm.json`).
  - Clients: `omb-deploy` (admin) and `omb-monitor` (viewer) with audience `omb-api`, and `other-app` (admin, audience `other-api`).
  - The bridge has `audiences=omb-api`, `omb.api.basic-auth=false` and a local admin `ada`.
- Expected:
  - An admin token reads `/api/config` (200). It validates a configuration with `POST` without CSRF token (200, `valid`).
  - Stop and start of a route with the token writes `route.stop` for `service-account-omb-deploy` to the audit log, and no `login` entries.
  - A viewer token gets 403 on `/api/config` and 200 on the overview.
  - These get 401: the `other-app` token (admin role, wrong audience), a token that is not valid, and no token. The audit log has refused tokens as user `bearer token`, without token text.
  - `ada` with HTTP Basic gets 401.

### T-131 An issuer without audience is refused
- Class: `ui.ApiTokensTest#anIssuerWithoutAudienceIsRefused`.
- Expected: no issuer and an issuer with an audience pass; an issuer without audience stops the start with a message naming `spring.security.oauth2.resourceserver.jwt.audiences`.

### T-132 Helm chart: bearer tokens and the Basic switch
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_api_bearer_tokens_and_basic_auth_switch`.
- Expected:
  - By default, `OMB_API_BASIC_AUTH=true` and no issuer.
  - `api.basicAuth=false`, `api.jwt.issuerUri` and two audiences become `OMB_API_BASIC_AUTH=false`, `SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI`, and the indexed `..._AUDIENCES_0_` and `..._AUDIENCES_1_`.
  - The chart refuses an issuer without audiences with "api.jwt.audiences is required with api.jwt.issuerUri".

### T-139 A version that is not released yet passes the checks
- Class: `dev.ReleaseScriptTest#anUnreleasedNextVersionPassesTheChecksAndIsNotReleased`; runs `dev/release.sh -C <temp folder>` on a small project (pom.xml, Chart.yaml, CHANGELOG.md, git repository).
- Steps: pom, chart version and appVersion `0.2.0`, CHANGELOG with an entry under `[Unreleased]` and release `0.1.0`, tag `0.1.0`.
- Expected: `version` prints `0.2.0`; `check` and `pr-check` pass; `plan` prints `none`.

### T-140 Versions that do not fit together are refused
- Class: `dev.ReleaseScriptTest#versionsThatDoNotFitTogetherAreRefused`.
- Expected: `check` exits with 1 and a message that names the file for each of these:
  - `0.2.0-SNAPSHOT` in the pom ("MAJOR.MINOR.PATCH").
  - A chart `version` or `appVersion` that is different from the pom.
  - `0.3.0` after release `0.1.0` ("0.1.1, 0.2.0 or 1.0.0").
  - A CHANGELOG release that is newer than the pom.
  - Entries left under `[Unreleased]` of a cut version.
  - A released version without its link at the end.
  - No `## [Unreleased]` section.
- `pr-check` also fails.

### T-141 A cut version is released once; then the version must be raised
- Class: `dev.ReleaseScriptTest#aCutVersionIsReleasedOnceAndThenTheVersionMustBeRaised`.
- Steps: pom `0.2.0`, CHANGELOG with sections `0.2.0` and `0.1.0`, tag `0.1.0`; then tag `0.2.0`.
- Expected before the tag: `plan` shows `release`. `notes 0.2.0` and `notes 0.1.0` show exactly their section. `notes 9.9.9` fails and names the version.
- Expected after the tag: `plan` shows `none`, and `check` passes. `pr-check` fails with "0.2.0 is already released" and the files to change.

### T-142 This repository's versions fit together
- Class: `dev.ReleaseScriptTest#thisRepositoryPassesTheChecks`.
- Expected: the pom version is `MAJOR.MINOR.PATCH`, and `check` passes without output. If the version has a CHANGELOG section, its release notes have subsections and no heading of another version.

### T-143 Helm chart: the default image is the released image of the chart version
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_image_defaults_to_the_released_image_of_the_chart_version`.
- Expected: `Chart.yaml` `version` equals `appVersion`; by default the container image is `ghcr.io/tokitaari/omb:<version>`; `image.repository` and `image.tag` still replace it.
- Failed before the chart change (image `omb:0.1.0`).

### T-144 SMB file names cannot leave the target directory (unit test)
- Class: `bridge.SmbFileNameValidationTest#rejectsNamesThatLeaveTheDirectoryOrAreReserved`, `#acceptsNamesThatOnlyLookSimilar` (23 cases).
- Expected: refused as message error: `../x.txt`, `../../etc/passwd`, `sub/../../x.txt`, `a/./b.txt`, `/abs.txt`, `sub//x.txt`, `sub/`, `..`, `.`, `.omb-tmp-order.xml`, `sub/.omb-tmp-x`, `CON`, `nul.txt`, `sub/COM1.log`, `LPT9`, `aux.tar.gz`, `prn`. Accepted: `..x.txt`, `x..txt`, `sub/con-tract.pdf`, `CONSOLE.txt`, `omb-tmp-x`, `.hidden`.
- 17 of the cases failed before the fix.

### T-145 A file name from message data cannot write outside the directory
- Class: `bridge.SmbFileNameIT#fileNameFromMessageDataCannotLeaveTheTargetDirectory`.
- Setup: route `name-from-header` writes to `fn-header/inbox` with `file-name: $simple{header.orderFile}`; `fn-header/keep.txt` holds `original`.
- Expected: a message with `orderFile=../keep.txt` goes to the dead-letter queue. `keep.txt` still contains `original`, and no other file is in `fn-header`. The bridge writes a message with `orderFile=day/order-1.txt` to `fn-header/inbox/day/order-1.txt`.
- Failed before the fix: the message was not parked (the file was written outside the target directory).

### T-146 Route expressions may only use message data (unit test)
- Class: `config.ExpressionPolicyTest` (55 cases).
- Expected:
  - The rules allow all expressions that the examples and tests of the repository use: `${body}`, `$simple{body.toUpperCase()}`, `${header.type} == 'order'`, `report-$simple{date:now:yyyy}-$simple{header.CamelSpringRabbitmqMessageId}.txt`, `${body.substring(0, 3)}`, `${body} regex '^[0-9]+$'`, and more.
  - The rules refuse each of these tokens with one error that names the token:
    - `${env:...}`, `$simple{env:...}`, `${sysenv.*}`, `${sys.*}`, `${properties:*}`, `${bean:*}`, `${ref:*}`.
    - `${camelContext.*}`, `${exchange.*}`, `${type:*}`, `getClass()`/`.class`, `${exchangeProperty.*}`.
    - Nested `${...}`, `${exception.*}`, `${bodyAs(java.io.File)}`, `${variable.*}`, `wait()`, `notify`.
  - The error shows what is allowed.
  - The rules check the filter, the transform and the target file name of each route.
- Background: checked live with Camel 4.24 before the fix: `${env:HOME}`, `${sysenv.HOME}`, `${properties:user.home}`, `${sys.user.home}`, `${camelContext.name}` and `${body.getClass().forName("java.lang.Runtime")}` all evaluate.
- Did not compile before the implementation.

### T-147 Database mode refuses an expression that reads a secret
- Class: `configstore.ConfigReloadIT#invalidOrUnsafeConfigurationIsRejectedAndNothingChanges` (extended).
- Expected: `PUT /api/config` with `transform: "${env:OMB_DB_PASSWORD}"` answers 400 with `omb.routes[2].transform: ${env:OMB_DB_PASSWORD} is not allowed.`; still one version.

### T-148 File mode checks expressions at start
- Class: `configstore.ExpressionPolicyStartTest`.
- Expected: in file mode with `${sysenv.OMB_DB_PASSWORD}`, the bridge does not start ("Cannot start with the route configuration: omb.routes[0].transform: ..."). With `omb.config.unrestricted-expressions=true`, it starts. In database mode with that setting, the bridge refuses to start.

### T-149 Probes and metrics on the management port; health details for admins only
- Class: `HealthEndpointIT` (3 tests); `ObservabilityIT`, `bridge.NamedConnectionsIT` and `tls.TlsBridgeIT` set `management.endpoint.health.show-details=always` because they read the components.
- Expected: the web port gives 404 for `/actuator/health`, also for an admin. On the management port, anonymous users and viewers see `status: UP` without `components`. Admins see the components. `/actuator/health/readiness` is `{"status":"UP"}` without login.

### T-150 Login throttling (unit test)
- Class: `ui.LoginThrottleTest` (6 tests, clock under test control).
- Expected:
  - 5 failures lock the user name (any case) for that address only, for 15 minutes. Then the count starts again.
  - A successful login sets the count back to zero.
  - 20 failures from one address with different names lock the address.
  - The bridge forgets failures that are older than the lock duration.
  - `failed` reports when a lock starts.

### T-151 Only slow password hashes for local users (unit test)
- Class: `ui.UiPropertiesTest`.
- Expected: the bridge accepts `{bcrypt}`, `{argon2}`, `{pbkdf2}` and `{scrypt}`, also with `@SpringSecurity_v5_8`. It refuses `{noop}`, `{sha256}`, `{MD5}`, `{SHA-1}`, `{ldap}`, no prefix and an empty hash. The message shows how to create a bcrypt hash.

### T-152 Failed logins are locked over real HTTP
- Class: `ui.SecurityHardeningIT#repeatedFailedLoginsLockTheUserNameForThatClient`, `#aClientTryingManyUserNamesIsLocked`. The settings are `max-failures=3` and `max-address-failures=6`. The client addresses come through `X-Forwarded-For` from the trusted local proxy.
- Expected:
  - After 3 wrong form logins from 203.0.113.5, the right password redirects to `/login?locked=15`.
  - HTTP Basic gets 429 with a `Retry-After` of approximately 900 s.
  - The same user from 203.0.113.6 and another user from 203.0.113.5 can still log in.
  - The page shows "Too many failed logins. Try again in 15 minutes.". `?locked=<b>x` shows nothing.
  - The audit log has `login.locked` with the address. Failed logins have "(from 203.0.113.5)".
  - 6 Basic failures with different names lock 203.0.113.77 for all users, but not 203.0.113.78.

### T-153 Security headers and no inline code
- Class: `ui.SecurityHardeningIT#pagesCarrySecurityHeadersAndNoInlineCode`.
- Expected:
  - The login page sends the Content-Security-Policy, `Referrer-Policy: same-origin`, a `Permissions-Policy`, `X-Frame-Options: DENY` and `nosniff`.
  - The bridge serves `/js/omb.js` without login.
  - `/login`, `/`, `/config` and `/audit` contain no inline `<script>`, no `on...=` handler, no `style="` and no `javascript:`.

### T-154 Session cookie behind a TLS proxy
- Class: `ui.SecurityHardeningIT#behindATlsProxyTheSessionCookieIsSecure`.
- Expected: over plain HTTP, the cookie is `HttpOnly; SameSite=Lax` without `Secure`. With `X-Forwarded-Proto: https`, it is also `Secure`, and the bridge sends HSTS. The login redirect is relative (`/login`).
- T-152 to T-154 were written together with the implementation and not run against `main`.

### T-155 Opening a dead-letter page is audited
- Class: `ui.WebUiIT#operatorReviewsResendsAndDeletesDeadLettersAndAdminSeesTheAuditLog` (extended).
- Expected: an audit entry `dead-letter.view` by `olga` for route `ui-rabbit` with detail `2 dead letters shown`.

### T-156 Dead-letter content can be hidden
- Class: `ui.DeadLetterContentHiddenIT`.
- Expected: with `omb.ui.hide-dead-letter-content=true`, the page of a dead letter with body `IBAN DE89 ...` does not contain `IBAN` or `DE89`. It shows "Content hidden", the header `ombDeadLetterReason` and the reason `unroutable`.

### T-157 Audit entries are log lines too (unit test)
- Class: `ui.AuditLogTest`.
- Expected: each `record` writes one INFO line of logger `omb.audit`. Examples: `olga dead-letter.resend ok route=orders target=ID:42` and `eve login failed: Bad credentials (from 203.0.113.5)`. The line has the key-value pairs `omb.audit.user`, `.action`, `.outcome`, `.route` and `.target`.

### T-158 No fallback passwords (unit test)
- Class: `config.NoDefaultPasswordsTest`.
- Expected: `application.yml` has `${OMB_DB_PASSWORD}`, `${RABBITMQ_PASSWORD:}` and `${IBMMQ_PASSWORD:}`, and no other default. The two empty defaults are for bridges with default connections that are off. `config/dev-local.yml` sets the three passwords of the compose stack.

### T-159 TLS versions and a warning without host name check (unit test)
- Class: `tls.TlsContextsTest#offersOnlyTls12And13`, `#warnsWhenHostNameVerificationIsOff`.
- Expected: the SSL context offers only `TLSv1.3` and `TLSv1.2`. This was also true before the change (the JDK default), and now the test makes sure of it. `verify-hostname: false` logs one WARN, and a normal context logs none. The warning test failed before the change.

### T-160 Overview names connections without host name check (unit test)
- Class: `ui.WeakTlsOverviewTest`.
- Expected: `ibmmq:central`, `rabbitmq:default`, `rabbitmq:partner` are listed; connections with host name check or without TLS are not; empty when none.

### T-161 Connection tests are audited
- Class: `configstore.ConfigEditorIT#theConnectionTestFindsMissingQueues` (extended).
- Expected: an audit entry `config.test` by `ada`, outcome `failed`, detail like `2 checks, 1 failed: ... omb.ed.missing ...`.

### T-162 Unexpected API errors keep internals in the log (unit test)
- Class: `configstore.ConfigApiErrorsTest`.
- Expected: a `RuntimeException` with a database host in its text gives 500 and `Internal error; the bridge log has the details under reference <uuid>.` without the host.

### T-163 Helm chart: separate ports and login settings
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_web_ui_and_management_use_separate_ports`, `test_login_and_session_settings`, `test_metrics_are_scrapeable` (extended).
- Expected:
  - Container ports `http` 8080 and `management` 8081. Service ports `http` 8080 and `management` 8081.
  - All probes and the ServiceMonitor use `management`. The scrape annotation port is `8081`.
  - Environment variables, each one settable: `OMB_SESSION_TIMEOUT` (`30m`), `OMB_UI_HIDEDEADLETTERCONTENT` (`false`), `OMB_UI_LOGIN_MAXFAILURES` (`5`), `OMB_UI_LOGIN_MAXADDRESSFAILURES` (`20`), `OMB_UI_LOGIN_LOCKDURATION` (`15m`).
- Failed before the chart change.

### T-164 Hidden dead-letter content cannot be downloaded
- Class: `ui.DeadLetterContentHiddenIT#theContentIsNotShown` (extended).
- Expected: with `omb.ui.hide-dead-letter-content=true`, the page has no *Download* link. `GET /routes/hidden-content/dead-letters/content?id=<id>` gives 403 without the content. The audit log has `dead-letter.download` `failed` with detail `content hidden (omb.ui.hide-dead-letter-content)`.
- Failed before the fix (the page offered *Download*, from PR 34).

### T-165 Helm chart: no service account token
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_pod_does_not_mount_a_service_account_token_by_default`.
- Expected: `automountServiceAccountToken: false` in the pod by default, `true` when set.
- Failed before the chart change.

### T-166 Helm chart: optional NetworkPolicy
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_network_policy_is_optional_and_limits_traffic`.
- Expected: by default, there is no NetworkPolicy. With `networkPolicy.enabled=true`:
  - Ingress to port `http` only from `ingressFrom`, and to port `management` only from `metricsFrom`.
  - Egress to DNS (53 UDP/TCP) and to the `egressPorts`.
- Failed before the chart change.

### T-167 Helm chart: warning for passwords in values
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_notes_warn_when_the_chart_creates_the_secret_from_values`.
- Expected: the install notes warn when the chart creates Secret `omb` from values, and not with `secrets.existingSecret`.
- Failed before the chart change.

### T-168 Database migrations with Flyway
- Class: `idempotency.DatabaseMigrationIT` (PostgreSQL in Testcontainers).
- Expected:
  - A new database gets all tables.
  - A database from the earlier `schema.sql` (with rows) gets version 0 (`0 BASELINE`, then `1 SQL` and the later versions) and keeps its rows.
  - A database with only some of the tables gets the missing tables.
  - When a migration user owns the tables, the user of the bridge can insert into `OMB_AUDIT_LOG`. But `UPDATE` and `DELETE` fail with `permission denied`. The bridge can manage the local users and the last logins.
- Failed before Flyway was added.

### T-169 Helm chart: optional migration user
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_optional_migration_user_owns_the_tables`.
- Expected: by default, there is no `OMB_DB_MIGRATION_*` environment variable. With `database.migrationUsername`, the value is the user name. The password comes from key `OMB_DB_MIGRATION_PASSWORD` of the Secret. The chart fills it from `secrets.databaseMigrationPassword`.
- Failed before the chart change.


### T-172 The build makes a CycloneDX SBOM
- Class: `build.SbomTest`.
- Expected: after a clean build, `META-INF/sbom/application.cdx.json` is on the classpath (and in the jar), with `bomFormat` `CycloneDX`, component `omb` and `proton-j` `0.35.0`.
- The test failed before the fix. The Spring Boot parent only manages the CycloneDX plugin, so the build made no SBOM. The 0.2.0 release workflow stopped when it copied the SBOM. Locally, an old file from an earlier build hid this problem.
## Manual live checks (step 1)

Run against `docker compose up -d` and `java -jar target/omb-*.jar`:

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

Observation: a RabbitMQ message without `content_type` arrived in IBM MQ as a JMS bytes message
with an RFH2 header (format `MQHRF2`). Resolved: IBM MQ targets now write `MQSTR` by default (T-12).

## Manual live checks (MQSTR and duplicate detection)

Run against `docker compose up -d` (now including PostgreSQL) with `config/example-routes.yml`:

| Check | Expected | Result 2026-12-09 |
|---|---|---|
| Publish `Bestellung 4711` (id `order-4711`), `Bestellung 4711 (Duplikat)` (id `order-4711`), `Bestellung 4712` (id `order-4712`) to `omb.in` | `DEV.QUEUE.2` holds `Bestellung 4711` and `Bestellung 4712`, both MQMD format `MQSTR` (`amqsbcg`, MQ REST message list) | Passed |
| `SELECT * FROM CAMEL_MESSAGEPROCESSED` | rows `rabbit-to-mq / order-4711` and `order-4712` | Passed |
| Restart the bridge, publish id `order-4711` again | consumed from `omb.in`, not delivered (`DEV.QUEUE.2` depth stays 2) | Passed |

## Manual live checks (step 3, SMB)

Run against `docker compose up -d` with `config/example-routes.yml` (`files-to-rabbit`: `local:/outbox` →
`omb.files`; `rabbit-to-files`: `omb.to.files` → `local:/inbox`, `file-name: delivery-$simple{date:now:yyyyMMdd-HHmmssSSS}.txt`):

| Check | Expected | Result 2026-12-09 |
|---|---|---|
| First attempt with `file-name: delivery-${date:now:...}.txt` | — | **Failed**: messages acknowledged, only an empty hidden temp file in `inbox` (content in an alternate data stream). Fixed by name validation (T-21, T-22) and `$simple{...}` in docs and example |
| Upload `rechnung-2001.xml`, `rechnung-2002.xml` to `outbox` with `smbclient` | both in `omb.files` in order; `outbox` empty except `.done`; both files in `outbox/.done` | Passed (screenshot 11) |
| Publish `Lieferschein 6001`, `Lieferschein 6002` to `omb.to.files` | two files `delivery-<timestamp>.txt` in `inbox` with that content, no temp files | Passed |
| Put `nach caching umbau` to `DEV.QUEUE.1` after switching IBM MQ to a cached connection | `NACH CACHING UMBAU` in `omb.out` | Passed |
| Application log | no WARN or ERROR | Passed |

## Manual live checks (dead-letter details and alert)

Local docker-compose stack. The bridge jar started with two more routes that always fail:

- `orders-to-mq`: RabbitMQ `omb.live.in` → IBM MQ `DEV.QUEUE.MISSING`, which does not exist. Dead letter RabbitMQ `omb.live.dlq`.
- `invoices-to-rabbit`: RabbitMQ `omb.live.in2` → RabbitMQ queue that is not declared. Dead letter IBM MQ `DEV.DEAD.LETTER.QUEUE`.

Prometheus v3.8.0 in Docker scraped the bridge every 5 s, with the rule that the chart renders (`window=5m`).

| Check | Result |
|---|---|
| Before any failure `/actuator/prometheus` lists `omb_dead_letters_total` 0.0 for both routes | OK |
| RabbitMQ dead letter (management UI, "Get messages"): body unchanged, `ombDeadLetterAttempts=3`, reason `MQRC_UNKNOWN_OBJECT_NAME` for `DEV.QUEUE.MISSING`, route, source, time | OK |
| IBM MQ dead letter (`dmpmqmsg`): format `MQHRF2`, properties route, source, attempts 2, reason `NO_ROUTE`, time | OK |
| Counters increase by one per dead letter, alert `OmbDeadLetters` fires per route with severity `warning` | OK |
| First run showed counters staying at 0.0: the jar had been repackaged by the mutation check of T-31; after rebuilding the jar the counters counted correctly | not a product bug, noted for completeness |
| Alert text first said "1.035 message(s)" (Prometheus extrapolates `increase()`); changed to "About N message(s)" with rounding | fixed |

Screenshots: `omb/dead-letters/01` to `04` in the project files.

## Manual live checks (web UI)

Local docker-compose stack, Keycloak 26.4 on port 8180 with realm `omb` (`src/test/resources/keycloak/omb-realm.json`). The bridge jar has local users `ada` (admin) and `vera` (viewer, both bcrypt) and OIDC registration `sso`. Routes: `orders-to-mq` (RabbitMQ → missing IBM MQ queue, dead letter RabbitMQ) and `mq-to-rabbit`. Playwright in Chrome did the steps.

| Check | Result |
|---|---|
| Login page offers "Log in with Keycloak" and the local login form | OK |
| `kate` logs in through Keycloak, sees the overview as operator with connections UP and Stop buttons | OK |
| Three orders parked; dead-letter page shows id, time, 3 attempts, reason `MQRC_UNKNOWN_OBJECT_NAME`, content | OK |
| After creating the missing queue, *Resend* delivers order 4801 to `DEV.QUEUE.MISSING` (depth 1); *Delete* removes order 4803 | OK |
| *Stop* on `mq-to-rabbit` (with confirmation) shows status Stopped and a Start button | OK |
| `ada` (local admin) sees all actions with user and outcome in the audit log | OK |
| `vera` (local viewer) sees the overview without buttons; `/audit` answers 403 | OK |
| First version counted dead-lettered messages as *Delivered* (Camel completes the exchange); now subtracted, covered by T-43 | fixed |

Screenshots: `omb/web-ui/05` to `11` in the project files.

## Manual live checks (configuration in the database)

Local docker-compose stack. The bridge jar has these settings:

- `omb.config.source=database`.
- Seed `OMB_CONFIG_SEEDFILE=file:/tmp/live/cfg-app.yml`. This is the same file as the application configuration, as in the Helm chart.
- `OMB_SMB_NAS_PASSWORD` is set.
- Local users `ada` (admin) and `olga` (operator).
- Routes `orders` (RabbitMQ → RabbitMQ) and `files` (RabbitMQ → SMB).

curl and the RabbitMQ management API did the steps. Playwright in Chrome made the screenshots.

| Check | Result |
|---|---|
| Seed `config/example-routes.yml` (password default `${OMB_SMB_PASSWORD:omb-secret}`): start refused with "Cannot start with the seed file ...: omb.smb.local.password: write a reference ..."; nothing stored | OK |
| The first version of this check stored the unsafe seed as version 1 before the check. This blocked each later start. Fixed and covered by T-62 | fixed |
| Start seeds version 1 (`system`); export shows `password: ${OMB_SMB_NAS_PASSWORD}`; `order 1` and `file 1` delivered | OK |
| `PUT` with `transfrom` gives 400 `omb.routes[2].transfrom: unknown setting (allowed: ...)`; a plain password fails validation, the diff shows it as `'******'` | OK |
| Validate shows the diff and `added: invoices`, `changed: orders`; `PUT` with comment gives version 2; `order 2` reaches `orders.out2` (nothing on `orders.out`), `invoice 7` arrives as `INVOICE 7`, `file 2` written to the share; log lists only `added: invoices, changed: orders` | OK |
| Broken filter on `invoices`: 409 "route 'invoices' could not be started: ... The previous configuration is active again."; `invoice 8` still delivered by the previous route; audit entry `failed` | OK |
| `olga` (operator) gets 403; no credentials gives 401 without `WWW-Authenticate` or redirect | OK |
| Restore of version 1 gives version 3 (`changed: orders`, `removed: invoices`); `order 3` reaches `orders.out` again | OK |
| Restart: runs version 3, logs that the 2 routes in the files are ignored; does not seed again | OK |
| Audit log shows `config.apply` (version 2, comment and changes), the failed apply and `config.restore` | OK |
| First version logged a `login` for every curl request with HTTP Basic; now only failed Basic logins are logged, covered by T-59 | fixed |

Screenshots: `omb/config-store/01` to `04` in the project files.

## Manual live checks (configuration editor)

Same set-up as the previous section, driven with Playwright in Chrome as `ada`.

| Check | Result |
|---|---|
| Editor shows mode, version, routes, SMB connections, draft, export links and versions | OK |
| *Add route*: choosing type `ibmmq` hides the SMB and exchange fields; route `invoices` saved to the draft | OK |
| The first version sent each field of the form. Thus a RabbitMQ target got `message-format: mqstr`, and the rules refused it. Hidden fields stayed visible, because CSS `display:block` won over `hidden`. Fixed, covered by T-63 | fixed |
| *Edit* on `orders`, new target queue saved; *Validate* shows `added: invoices`, `changed: orders` and the coloured diff | OK |
| *Test connections*: all six endpoints OK, SMB share reachable | OK |
| *Apply* with comment: "Version 2 is active: added: invoices, changed: orders"; log shows only these routes rebuilt | OK |
| Format switch to JSON converts the draft | OK |
| SMB connection with a plain password: saved to the draft, *Validate* refuses it with the reference to write | OK |
| *Restore* on version 1: "Version 3 is active: changed: orders, removed: invoices" | OK |
| *Import file* with a JSON export: format switches to JSON, *Validate* shows `changed: orders` | OK |

Screenshots: `omb/config-editor/01` to `08` in the project files.

## Manual live checks (SMB stable-for)

Local docker-compose stack, database mode, route `inbox` (SMB `stable-live` → RabbitMQ `omb.stable.out`), driven with Playwright in Chrome and `smbclient`.

| Check | Result |
|---|---|
| Editor: the field *Unchanged for (before reading)* appears for an SMB source; `15s` entered, *Validate* shows `+        stable-for: 15s` and `changed: inbox`; *Apply* gives version 2 | OK |
| Bridge started with `stable-for: 15s`: the Camel endpoint uses `readLockMinAge=15000&readLockTimeout=25000` | OK |
| Changed to `20s` without restart; `invoice-4.xml` uploaded with `smbclient` is delivered after 20 s and moved to `.done` | OK |
| Files created directly in the Samba container's file system (not through SMB) were not listed by Samba until the next SMB write; a side effect of the test set-up, not of the bridge. Writers use SMB, which the check above covers | note |

Screenshots: `omb/smb-stable-for/01` and `02` in the project files.

## Manual live checks (dead-letter retention)

Local docker-compose stack, route `orders` (RabbitMQ → missing queue, dead letter `omb.ret.dlq` with `retention: 45s`), job every 15 s.

| Check | Result |
|---|---|
| `order 4711` parked at 18:23:32; the dead-letter page says "deleted 45s after they were parked" and "Expires 2026-12-09 18:24 UTC" | OK |
| The run at 18:24:21 deletes it (log "Deleted 1 expired dead letter(s)"); the page shows "No dead letters" | OK |
| Audit log: `system`, `dead-letter.expire`, route `orders`, "1 dead letter older than 45s deleted"; `omb_dead_letters_expired_total{route="orders"} 1.0` | OK |

Screenshots: `omb/dead-letter-retention/01` and `02` in the project files.

## Manual live checks (Azure Service Bus)

Local docker-compose stack with `--profile servicebus` (emulator on `localhost:5673`). The bridge is in database mode with this seed:

- Route `sb-orders`: queue `omb.in` → RabbitMQ.
- Route `to-azure`: RabbitMQ → queue `omb.out`, with duplicate detection.
- Route `sb-events`: topic `omb.events`/`omb` → IBM MQ `DEV.QUEUE.2`.
- Connection `local` as `${OMB_SERVICEBUS_LOCAL_CONNECTION_STRING}`.

| Check | Result |
|---|---|
| `order 1..3` sent to `omb.in` arrive in order in `omb.live.sb.orders`; `omb.in` is empty afterwards | OK |
| `invoice 7`, `invoice 8` published to RabbitMQ arrive in `omb.out` in order (RabbitMQ messages without id get `MessageId` `no-id:...`) | OK |
| `event A`, `event B` published to the topic arrive in `DEV.QUEUE.2` | OK |
| Editor: Service Bus connection `azure` (Entra ID) added with the form; route form with type `servicebus`, topic, subscription, sessions; the hidden SMB connection field is disabled and not sent | OK |
| Connection test: all emulator endpoints OK. The session source on `contoso.servicebus.windows.net`, which does not answer, first showed OK ("no session waiting"). Now it fails with "no answer from Service Bus within 10 s" (fixed, see T-77) | Fixed |
| Applying route `sessions-demo` (session queue `omb.sessions` → RabbitMQ) through the API gives version 2 without restart; 6 messages in sessions `kunde-1` and `kunde-2` arrive, each session in order | OK |

Screenshots: `omb/service-bus/01` to `05` in the project files.

## Manual live checks (Service Bus dead letters)

Local docker-compose stack with `--profile servicebus`, database mode, and these routes:

- `orders`: RabbitMQ → missing queue, dead letters in Service Bus `omb.dlq` with `retention: 1h`.
- `events`: topic `omb.events`/`omb` → missing queue, dead letters in `omb.dlq.events`.

| Check | Result |
|---|---|
| `Bestellung 4711..4713` appear in order on the dead-letter page with reason, time, attempts and expiry | OK |
| *Delete* on the middle one removes only it; *Resend* on the first: it fails again and is parked again at the end under a new id | OK |
| `omb.dlq` afterwards: `4713` deferred with delivery count 1, `4711` active; the queue's own dead-letter queue is empty | OK |
| Route `events` (topic source): no *Resend* button, the page explains why | OK |

Screenshots: `omb/service-bus-dead-letters/01` to `04` in the project files.

## Manual live checks (local quick start)

Commands of the README *Quick start* on a fresh RabbitMQ container: `docker compose --profile keycloak up -d`, `mvn package -DskipTests`, then the bridge with `config/example-routes.yml`, `config/dev-local.yml` and `config/dev-oidc.yml`. Driven with Playwright in Chrome. Screenshots in the project files (`omb/dev-quickstart/`).

| Check | Result |
|---|---|
| RabbitMQ has the queues `omb.in`, `omb.out`, `omb.files`, `omb.to.files` (durable) and accepts `omb` / `omb-secret` | OK |
| Bridge starts with the three files and reports health UP | OK |
| Login page offers the local form and "Log in with Keycloak" | OK |
| `ada` / `ada-pass` logs in locally as admin, all connections UP | OK |
| `kim` logs in through Keycloak as admin, `vic` as viewer | OK |
| `nora` is authenticated by Keycloak and refused by the bridge with 403 | OK |
| A message published to `omb.in` arrives in IBM MQ `DEV.QUEUE.2` (route `rabbit-to-mq`) | OK |

## Manual live checks (development guide)

Every command of `docs/start-dev.md` run as written on a stack reset with `docker compose down`, profiles `keycloak` and `servicebus`.

| Check | Result |
|---|---|
| Stack and Keycloak start; `http://localhost:8180/realms/omb` answers | OK |
| Bridge starts with `java -jar` and with `SPRING_CONFIG_ADDITIONALLOCATION=... mvn spring-boot:run`, all example routes started, health UP | OK |
| RabbitMQ `omb.in` to IBM MQ `DEV.QUEUE.2` (read with `amqsget`) | OK |
| IBM MQ `DEV.QUEUE.1` (`amqsput`) to RabbitMQ `omb.out`, upper-cased | OK |
| SMB upload to `outbox` arrives in `omb.files`, file moved to `outbox/.done` | OK |
| RabbitMQ `omb.to.files` becomes `inbox/delivery-<timestamp>.txt` | OK |
| `routes.local.yml` with the Service Bus route: five routes start; the Python snippet sends to `omb.in` and the message arrives in `omb.out` | OK |
| Found during the check of the first draft: a second file with `omb.routes` replaced the example routes, and did not add to them. The guide now copies the example routes. `-Dspring-boot.run.arguments` splits the file list at commas, so the guide now uses the environment variable. `mkdir outbox` fails, because the bridge already created it (removed) | fixed in the guide |

## Manual live checks (DPCU loopback test setup)

Run against `docker compose --profile servicebus up -d` with the commands of `docs/start-dev.md`, section 8. Screenshots in the project files (`omb/loopback-setup/`).

| Check | Result |
|---|---|
| `dev/loopback-setup.sh` creates the six shares (listed by `smbclient -L`), the IBM MQ queues, alias and authority records, the RabbitMQ queues, exchange and binding; exit code 0 | OK |
| Running it a second and third time changes nothing and exits with 0 | OK |
| Bridge started with `config/loopback-test.yml` starts the six routes; all connections UP | OK |
| `--verify`: one file per pair arrives in `smb_from_DPCU1`, `smb_from_DPCU2` and `smb_from_DPCU3`; the source files move to `.done` | OK (three runs) |
| `--verify` with the bridge stopped and `VERIFY_TIMEOUT=5`: FAIL for each pair, exit code 1 | OK |
| Share `smb_from_DPCU2` made unusable: the message is parked in `rabbit_dlq_from_DPCU2` after 4 attempts and shown only for route `DPCU2-rabbit-to-smb`; after repairing the share and *Resend* it arrives in `smb_from_DPCU2` | OK |
| Dead-letter page of `DPCU1-ibm-to-smb` browses `ibm_dlq_from_DPCU1` without an authority error | OK |
| Bridge in database mode: `--api http://localhost:8080 --verify` stores version 2 with the six added routes, then PASS for all three pairs | OK |
| macOS shell (2026-12-10): the script of PR #17 ran with GNU bash 3.2.57 (container image `bash:3.2` with curl and docker compose). It stops with `PAIRS: bad array subscript` and "Samba does not list the new shares", exit code 1 | reproduced |
| zsh 5.9 (2026-12-10): `echo a # b` pasted into an interactive zsh prints `a # b`; the loopback command of the guide from PR #17 pasted with its comment fails with `unknown option: #` | reproduced |
| Section 8 of `docs/start-dev.md`, pasted block by block into an interactive zsh 5.9 after `docker compose --profile servicebus down`. Result: `up -d --wait`, setup exit code 0, bridge with six routes, and `--verify` PASS for all three pairs. `source dev/loopback-setup.sh` in zsh refuses with a message, and the shell continues to run. `zsh dev/loopback-setup.sh --dry-run` runs with bash | OK |
| First cold run from zsh: the script stopped with `curl: (56) Recv failure` because the RabbitMQ management API answered some seconds after the container was healthy; the script now waits for it (up to 60 s) | fixed |
| The fixed script with bash 3.2.57: setup exit code 0, `--verify` PASS for all three pairs; with the bridge stopped and `VERIFY_TIMEOUT=5` FAIL for each pair, exit code 1; with the bash 5 of Linux still PASS | OK |

## Manual live checks (RHEL 9 with Podman Quadlet)

Image `omb:0.3.0` with the health probe, `e2e/rhel-quadlet-e2e.sh` in the cloud build environment.
Screenshots in the project files under `omb/rhel-quadlet/`.

| Check | Expected | Result 2026-12-12 |
|---|---|---|
| `e2e/rhel-quadlet-e2e.sh` | T-180 to T-186 pass | All 7 passed (01) |
| Target host after the run: services, timers, backup, `podman auto-update` with a broken image | Both services active and healthy, two timers, one dump, `rolled back` | As expected (02) |
| `/etc/containers/systemd/omb.container` as written by the role | No passwords, restrictions as in T-179 | As expected (03) |
| First runs of the end-to-end test | | Found and fixed: the health check as plain string needs `/bin/sh`, and the image does not have it. Thus the bridge never became healthy, and systemd killed it after the start timeout. Now it is in exec form |
| Ubuntu 26.04 (systemd 259) as target host | | Does not boot in the build environment ("Failed to set RLIMIT_CORE"), hence Ubuntu 25.10 (systemd 257, Podman 5.4 as in RHEL 9.6) |
| Image `omb:0.3.0` built with the license files | `/licenses/LICENSE` and `NOTICE`, label `org.opencontainers.image.licenses=Apache-2.0`, base and runtime license files kept | As expected: both files in `/licenses/`, the label set, 30 module folders in `/opt/java/legal`, `copyright` files of the Debian packages in `/usr/share/doc` (2026-12-12) |
| Real RHEL 9 host with SELinux enforcing, `dnf`, firewalld | Role passes, no AVC denials | Not done: no RHEL host in the build environment; to be checked on a customer test host |

## Manual live checks (Kubernetes with Ansible and GitOps)

kind cluster in the cloud build environment, helm 4.3.3, ansible-core 2.22.1 with kubernetes.core
6.6.0. Screenshots in the project files under `omb/kubernetes-ansible/`.

| Check | Expected | Result 2026-12-12 |
|---|---|---|
| `e2e/kind-e2e-ansible.sh` | T-193 to T-198 pass | All 6 passed, twice (01) |
| Push to `ghcr.io/tokitaari/charts` and `cosign sign` in the release workflow | Chart pushed and signed | Not run: needs the release workflow's token and OIDC identity; first checked at the next release (then make the package public) |
| Argo CD syncing `deploy/gitops/argocd/application.yaml` | Application healthy | Run on 2026-12-13, see "Manual live checks (Argo CD)" |

## Manual live checks (Argo CD)

kind cluster in the cloud build environment, with Argo CD v3.6.6 (upstream `install.yaml`) and Gitea 1.25 as the Git server. RabbitMQ and PostgreSQL ran in the namespace `messaging`.

- The root application watched `apps/` of a Gitea repository with `repository.yaml` and a copy of `application.yaml`. The copy had no IBM MQ or SMB share, the local user `ada` and a branding title.
- Argo CD pulled the chart `0.3.0` from `ghcr.io/tokitaari/charts`.
- The cluster nodes have no direct internet access there. Thus the host pulled the images `ghcr.io/tokitaari/omb:0.3.0` and `0.2.1` from ghcr.io and loaded them into kind.
- Screenshots are in the project files under `omb/argocd-sync/`.

| Check | Expected | Result 2026-12-13 |
|---|---|---|
| Apply the root application | `gitops` and `omb` Synced and Healthy, readiness UP, web UI login works | As expected within 60 s; footer "Version 0.3.0 (da6e988)" (01, 02) |
| Message through route `orders` (RabbitMQ `orders.in` to `orders.out`) | Arrives | Arrived |
| Commit a new `branding.settings.title` | Argo CD syncs, the pod is replaced, the UI shows the new title | Synced and rolled out 62 s after the push, without a manual refresh (03) |
| Scale the Deployment to 0 by hand | `selfHeal` restores 1 replica | Restored after 3 s |
| Commit `targetRevision: 0.2.1` (ghcr.io) | Error, cluster unchanged | `ComparisonError` "ghcr.io/tokitaari/charts/omb:0.2.1: not found"; the bridge kept running (04) |
| Commit `targetRevision: 0.2.1` from a local OCI registry holding the released packages 0.2.1 and 0.3.0 (checksums verified) | Rollback to 0.2.1 | Rolled out in 13 s, readiness UP, footer "Version 0.2.1 (e6923be)" (05) |
| Commit `targetRevision: 0.3.0` from ghcr.io again | Forward to 0.3.0 | Synced and Healthy, footer "Version 0.3.0 (da6e988)", a second message arrived; history shows 0.3.0, 0.2.1, 0.3.0 (06, 07) |
| cosign signature check by Argo CD | Not a feature of Argo CD | Documented in `docs/installation-guide.md`; `cosign verify` was not run here (the Sigstore TUF host is blocked) |

## Manual live checks (RHEL role on Rocky Linux 9)

Rocky Linux 9.9 (systemd 252, Podman 5.8, container-selinux 2.250, firewalld 1.3.4) as a privileged
systemd container; packages from `dl.rockylinux.org`, image `omb:0.3.0` built from main.

| Check | Expected | Result 2026-12-13 |
|---|---|---|
| `HOST_IMAGE=omb-e2e/rocky9 e2e/rhel-quadlet-e2e.sh` | T-180 to T-186 and T-200 pass | All 8 passed |
| From outside the test host: `curl http://<host>:8080/login` and `:8081/actuator/health` | Web UI reachable through firewalld, management port not | 200 for 8080; 8081 not reachable (bound to 127.0.0.1) |
| SELinux enforcing | No AVC denials with `:Z` labels | Not possible in a container (`getenforce`: Disabled); needs a Rocky/Alma/RHEL 9 VM: T-203 with `TARGET=local`, see below |

## Manual live checks (RHEL role in a VM, SELinux enforcing)

The cloud build environment has no KVM. A Rocky Linux 9.9 GenericCloud VM in QEMU without hardware
virtualization started correctly (SELinux `Enforcing`, Podman 5.8.5, container-selinux 2.250).
But Java was approximately 50 times slower than usual: `java -version` in the bridge image took
80 s. Thus, the health probe of the bridge (timeout 10 s) cannot pass in this VM. Do the full test
in a VM with hardware virtualization, for example UTM on a Mac (`docs/testing/rhel-vm.md`).

| Check | Expected | Result 2026-12-13 |
|---|---|---|
| `TARGET=local e2e/rhel-quadlet-e2e.sh` inside the Rocky Linux 9.9 test container (image `ghcr.io/tokitaari/omb:0.3.1`) | T-180 to T-186 and T-200 pass; T-203 fails (SELinux disabled in a container) | As expected |
| `HOST_IMAGE=omb-e2e/rocky9 e2e/rhel-quadlet-e2e.sh` (container mode, after the change) | T-180 to T-186 and T-200 pass | All 8 passed |
| SELinux commands of T-203 in the emulated Rocky Linux 9.9 VM | Labels read, `ausearch` start time accepted, a denial found with `dontaudit` off | As expected |
| `ksvalidator -v RHEL9 e2e/rhel/rocky9-cis-l2.ks` in Rocky Linux 9.9 (pykickstart 3.32.15) | File valid | Valid |
| `TARGET=local CIS_SCAN=1 e2e/rhel-quadlet-e2e.sh` in the Rocky Linux 9.9 test container, with `getenforce` hidden so that T-203 is not done | T-180 to T-186, T-200 and T-205 pass | All 9 passed (image 0.3.2; 0 rules broken, 71 pass and 6 fail after; most rules are not applicable in a container) |
| `sudo e2e/rhel-vm-test.sh` as a sudo user in the Rocky Linux 9.9 test container. Checkout of 0.3.3 with the new script, Ansible from `python3.12 -m pip install ansible` as the user, `getenforce` hidden | The script finds the Ansible of the user. T-180 to T-186, T-200 and T-205 pass. The user owns the log and `cis-results` | All 9 passed (0 CIS rules broken), the user owns the files |
| `sudo e2e/rhel-vm-test.sh` in the Rocky Linux 9.9 test container with `audit` installed. This is after the audit rule and the second waiver (role files of this change on release 0.3.3) | T-180 to T-186, T-200 and T-205 pass. `/etc/audit/rules.d/omb-privileged.rules` has the rule for `/usr/bin/fusermount3` | All 9 passed, rule file written (mode 0600), second run `changed=0` |
| `TARGET=local CIS_SCAN=1 e2e/rhel-quadlet-e2e.sh` on the CIS Level 2 Rocky Linux 9 VM from `e2e/rhel/rocky9-cis-l2.ks` | All 10 checks pass | 2026-12-14, Rocky Linux 9.9 aarch64 in UTM, release 0.3.3: T-180 to T-186, T-200 and T-203 passed (SELinux Enforcing, `container_t`, no AVC denials). T-205 failed: 2 rules broken, 362 pass and 12 fail or error after. `audit_rules_privileged_commands`: Podman installs `fuse3` with the setuid program `/usr/bin/fusermount3`, which has no audit rule. `file_permissions_ungroupowned`: files in the container image layers under `/var/lib/containers/storage/overlay` have groups 42 and 43 of the images. |
| `sudo e2e/rhel-vm-test.sh` on a new CIS Level 2 Rocky Linux 9.9 aarch64 VM in UTM, installed with the 0.3.4 kickstart, release 0.3.4 | All 10 checks pass | 2026-12-15: all 10 passed. T-203: SELinux Enforcing, `container_t`, no AVC denials. T-205: 0 rules broken, 364 pass and 9 fail or error after (the rules that failed already failed before the role). |
| The new `%post` lines of the 0.3.5 kickstart in a Rocky Linux 9.9 container with systemd. `bluez`, `rsyslog` and `systemd-journal-remote` are active. User `admin` is in `wheel` without a password change date. SSH host keys from `sshd-keygen@.service` have mode 0640. Then `oscap xccdf eval --rule` with the tailored profile for the 10 rules of the 0.3.4 run | The rules of the kickstart pass | 2026-12-15: before, 5 rules failed: `service_bluetooth_disabled`, `socket_systemd-journal-remote_disabled`, `file_permissions_sshd_private_key`, `sshd_limit_user_access`, `accounts_password_last_change_is_in_past`. `ensure_journald_and_rsyslog_not_active_together` is not applicable in a container. After, all pass: keys `0600`, units masked, `sshd -T` shows `allowgroups wheel`, only journald active. With `~/.local/bin` in `PATH`, `root_path_all_dirs` fails. With `/usr/sbin:/usr/bin`, it passes. A full scan with the tailoring file shows the two password rules as `notselected`. |

## Results

| Date | Commit | Command | Result |
|---|---|---|---|
| 2026-12-09 | eff554e | `mvn verify` | 4 run, 0 failures, 0 errors, 0 skipped |
| 2026-12-09 | step 2 branch | `mvn verify` | 7 unit + 9 integration run, 0 failures, 0 errors, 0 skipped |
| 2026-12-09 | MQSTR/dedup branch | `mvn verify` | 9 unit + 14 integration run, 0 failures, 0 errors, 0 skipped |
| 2026-12-09 | SMB branch, before caching fix | `mvn verify` | 28 unit + 19 integration run, 1 failure, 1 error. `IbmMqToRabbitMqBridgeIT` got a `NullPointerException` in the IBM MQ client (`JmsConnectionKeepAliveThread`). At that time, the bridge opened and closed connections for each operation. The second failure came from the first (messages left in the queue) |
| 2026-12-09 | SMB branch, with cached IBM MQ connection | `mvn verify` twice | 28 unit + 19 integration run, 0 failures, 0 errors, 0 skipped (both runs) |
| 2026-12-09 | Kubernetes branch | `python3 -m unittest discover -s deploy/helm/omb/tests` | 8 run, all passed (all 8 failed before the chart existed) |
| 2026-12-09 | Kubernetes branch | `e2e/kind-e2e.sh` | first runs failed on test set-up (image loading, RabbitMQ cookie permissions, two timing checks in the script); after fixing the script: 5 of 5 passed, twice, the second from a clean state |
| 2026-12-09 | dead-letter branch | `mvn verify` | 31 unit + 23 integration run, 0 failures, 0 errors, 0 skipped (T-31/T-32 failed before the implementation) |
| 2026-12-09 | dead-letter branch | mutation: counter increment removed | T-31 fails, so the metric test detects a missing count |
| 2026-12-09 | dead-letter branch | `python3 -m unittest discover -s deploy/helm/omb/tests` | 9 run, all passed (T-34 failed before the template existed) |
| 2026-12-09 | web UI branch | `mvn verify` | 35 unit + 37 integration run, 0 failures, 0 errors, 0 skipped (new tests failed before their implementation; `WebUiIT` T-43 failed with the old *Delivered* count) |
| 2026-12-09 | web UI branch | `python3 -m unittest discover -s deploy/helm/omb/tests` | 13 run, all passed (the 4 new web UI tests failed before the chart changes) |
| 2026-12-09 | config-store branch | `mvn verify` | 56 unit + 46 integration run, 0 failures, 0 errors, 0 skipped (`ConfigReloadIT`, `ConfigFileModeIT`, `ConfigSeedIT` and the audit assertion of T-59 failed before their implementation) |
| 2026-12-09 | config-store branch | `python3 -m unittest discover -s deploy/helm/omb/tests` | 16 run, all passed (the 3 new T-61 tests failed before the chart changes) |
| 2026-12-09 | config-editor branch | `mvn verify` | 64 unit + 54 integration run, 0 failures, 0 errors, 0 skipped (`DraftEditorTest` did not compile and the new integration tests failed before their implementation; the type-filter test of T-63 failed before the fix) |
| 2026-12-09 | smb-stable-for branch | `mvn verify` | 67 unit + 55 integration run, 0 failures, 0 errors, 0 skipped (the new validation and URI tests failed before the implementation; T-73 fails when the minimum age is fixed at 1000 ms) |
| 2026-12-09 | dead-letter retention branch, first run | `mvn verify` | 68 unit + 56 integration run, 3 errors. `WebUiIT` (2) got a `NullPointerException`, because the retention lookup of the route mapped a missing retention to `null` before `findFirst()`. `SmbToRabbitMqBridgeIT` timed out one time (passed alone after that) |
| 2026-12-09 | dead-letter retention branch, after the fix | `mvn verify` | 124 run (68 unit + 56 integration), 0 failures, 0 errors, 0 skipped |
| 2026-12-09 | azure-service-bus branch | `mvn verify` | 148 run (84 unit + 64 integration), 0 failures, 0 errors, 0 skipped; afterwards `ServiceBusBridgeIT` (7) and `ConnectionTesterIT` again after the connection-test fix, all passed (the new unit tests did not compile before the implementation) |
| 2026-12-09 | azure-service-bus branch | `python3 -m unittest discover -s deploy/helm/omb/tests` | 17 run, all passed (T-78 failed before the chart change) |
| 2026-12-09 | service-bus-dead-letters branch | `mvn verify` | 152 run (84 unit + 68 integration), 0 failures, 0 errors, 0 skipped (T-79 did not compile before the store existed) |
| 2026-12-09 | dev-quickstart branch | `mvn verify` | 163 run (86 unit + 77 integration), 0 failures, 0 errors, 0 skipped (T-81 failed before the files existed; T-80 fails when `ada` is not admin in `config/dev-local.yml`) |
| 2026-12-10 | loopback-setup branch | `mvn verify` | 173 run (96 unit + 77 integration), 1 failure. `ServiceBusBridgeIT.queueMessagesAreForwardedInOrderAndCompleted` peeked `sb.in` directly after the 30th message got to RabbitMQ. The message was not completed yet. The test failed again in 2 of 2 single runs. It passed one time without the branch changes, which do not touch it. The bridge completes the Service Bus message after the exchange is finished. Thus the test now waits up to 10 s for an empty queue |
| 2026-12-10 | loopback-setup branch, after the test fix | `ServiceBusBridgeIT` alone | 7 run, 0 failures, 0 errors, 0 skipped |
| 2026-12-10 | loopback-macos branch | `mvn test -Dtest=LoopbackSetupTest,DevSetupTest` | 14 run, 0 failures (the bash 3.2 test and the platform test failed before the fix); no other code changed |
| 2026-12-10 | loopback-zsh branch | `mvn test -Dtest=LoopbackSetupTest,DevSetupTest` | 17 run, 0 failures (the zsh guide test, the sh restart test, the comment test and the RabbitMQ wait test failed before the fix); then again with bash 3.2.57: setup exit 0, `--verify` PASS for all three pairs |
| 2026-12-10 | loopback-copy-safe-hints branch | `mvn test -Dtest=LoopbackSetupTest,DevSetupTest` | 19 run, 0 failures (the two hint tests failed before the change); hints checked with bash 3.2.57 and pasted into zsh 5.9 |
| 2026-12-10 | MacBook Air (Apple silicon, zsh 5.9) | `mvn verify` | failed first: all 41 integration tests with `Could not find a valid Docker environment` (Testcontainers); passed with `DOCKER_HOST` exported from the Docker context. Loopback setup: `--verify` PASS for all three pairs |
| 2026-12-10 | loopback-copy-safe-hints branch after merging main (named connections) | `mvn test` | 125 run, 0 failures, 0 errors |
| 2026-12-11 | tls branch | `mvn verify` | 251 run (151 unit + 100 integration), 0 failures, 0 errors, 0 skipped (the new unit tests did not compile before the implementation; in `TlsConnectionsIT` the RabbitMQ test without host name verification failed until only the socket factory was set, see T-90) |
| 2026-12-11 | tls branch | `python3 -m unittest discover -s deploy/helm/omb/tests` | 21 run, all passed (the 4 new T-92 tests failed before the chart changes) |
| 2026-12-11 | tls branch | mutation: IBM MQ socket factory without host name verification | `TlsContextsTest.verifiesTheHostNameUnlessSwitchedOff` fails |
| 2026-12-11 | tls-editor branch | `DraftEditorTest`, `TlsErrorsTest`, `ConnectionTesterTlsIT`, `ConfigEditorIT` | 12 + 7 + 10 + 9 run, 0 failures (`TlsErrorsTest` did not compile before `TlsErrors` existed; its server-without-TLS and client-certificate tests failed until the test server answered like RabbitMQ and stopped writing after the handshake; the IBM MQ client-certificate test failed until AMQ9503 was explained) |
| 2026-12-11 | tls-editor branch, first full run | `mvn verify` | 159 unit tests passed. The integration run stopped in `TlsConnectionsIT.ibmMqVerifiesHostNameAndPeerName`. `REFRESH SECURITY TYPE(SSL)` on QM3 did not return for more than 10 minutes, while the local compose stack also ran (no channel was running). After that, the same two TLS classes passed together. It is possible that the cause is a rare hang of the queue manager, and not the change |
| 2026-12-11 | tls-editor branch, second full run (compose stack stopped) | `mvn verify` | 270 run (159 unit + 111 integration), 0 failures, 0 errors, 0 skipped |
| 2026-12-11 | shared-dead-letters branch | `mvn verify` | 279 run (164 unit + 115 integration), 0 failures, 0 errors, 0 skipped (T-97 to T-100 and the changed T-82 failed before the implementation; see T-101 for the Service Bus class) |
| 2026-12-11 | message-errors branch | `mvn verify` | 299 run (177 unit + 122 integration), 2 failures. `DeadLetterDetailsIT` (T-31, T-32) used a failing transform to test retries. This is now a message error that the bridge parks after one attempt. The test now uses a missing target queue. `DeadLetterDetailsIT` alone after that: 2 run, 0 failures. The new tests T-102 to T-108 failed before the implementation (T-102: 6 of 8) |
| 2026-12-11 | branding branch | `mvn verify` and `python3 -m unittest discover -s deploy/helm/omb/tests` | 309 run (184 unit + 125 integration), 0 failures, 0 errors, 0 skipped; chart: 22 run, 0 failures. T-109 to T-116 did not compile before the implementation; T-117 failed on `main`; T-118 failed before the chart change |
| 2026-12-11 | branding branch, footer logo | `mvn verify -Dtest=BrandingTest -Dit.test=BrandingIT,WebUiIT` | BrandingTest 8, BrandingIT 2, WebUiIT 7 run, 0 failures (T-119 did not compile before the implementation) |
| 2026-12-11 | dark-mode logos branch | `mvn verify` | 312 run (186 unit + 126 integration), 0 failures, 0 errors, 0 skipped. T-120 did not compile before the implementation; live check with `config/branding-example.yml`: the browser loads `logo.svg`/`group.svg` in light and `logo-dark.svg`/`group-dark.svg` in dark system mode |
| 2026-12-11 | dark-mode logos branch, badge color | `mvn verify` | 313 run (187 unit + 126 integration), 0 failures, 0 errors, 0 skipped. T-121 did not compile before the implementation; live check: `/branding/theme.css` has `--env-bg:#b3261e` in `:root` and `#ffd166` with black text in the dark blocks |
| 2026-12-11 | oidc-groups branch | `mvn verify` and `python3 -m unittest discover -s deploy/helm/omb/tests` | 317 run (188 unit + 129 integration), 0 failures, 0 errors, 0 skipped; chart: 23 run, 0 failures. T-124 to T-126 did not compile before the implementation; T-127 failed before the chart change |
| 2026-12-11 | oidc-groups branch after merging main (PR 27, 29) | `mvn verify -Dit.test=BrandingIT,OidcLoginIT` and the chart tests | 190 unit + 7 integration run, 0 failures; chart: 23 run, 0 failures |
| 2026-12-11 | optional-brokers branch | `mvn verify` and `python3 -m unittest discover -s deploy/helm/omb/tests` | 313 run (186 unit + 127 integration), 0 failures, 0 errors, 0 skipped; chart: 23 run, 0 failures. T-135 did not compile before the implementation; T-136 failed with the old `application.yml`; T-138 failed before the chart change |
| 2026-12-11 | optional-brokers branch after merging main (PR 27, 29); its tests renumbered T-135 to T-138 | `mvn verify -Dit.test=SmbOnlyIT,BrandingIT` and the chart tests | 188 unit + 4 integration run, 0 failures; chart: 23 run, 0 failures |
| 2026-12-11 | optional-brokers branch after merging main (PR 30) | `mvn verify -Dit.test=SmbOnlyIT` and the chart tests | 191 unit + 2 integration run, 0 failures; chart passed |
| 2026-12-11 | api-tokens branch | `mvn verify` and `python3 -m unittest discover -s deploy/helm/omb/tests` | 317 run (187 unit + 130 integration), 0 failures, 0 errors, 0 skipped; chart: 23 run, 0 failures. T-129 and T-131 did not compile before the implementation; T-132 failed before the chart change; T-130 found the duplicate audit entry for refused tokens before it was fixed |
| 2026-12-11 | api-tokens branch after merging main (PR 27, 29) | `mvn verify -Dit.test=ApiTokenIT,BrandingIT` and the chart tests | 189 unit + 7 integration run, 0 failures; chart: 23 run, 0 failures |
| 2026-12-11 | api-tokens branch after merging main (PR 30) | `mvn verify -Dit.test=ApiTokenIT,OidcLoginIT` and the chart tests | 192 unit + 10 integration run, 0 failures; chart passed |
| 2026-12-11 | api-tokens branch after merging main (PR 28) | `mvn verify -Dit.test=ApiTokenIT,SmbOnlyIT` and the chart tests | 193 unit + 7 integration run, 0 failures; chart: 25 run, 0 failures |
| 2026-12-11 | dead-letter-content branch (with main up to PR 29) | `mvn verify` | 317 run (189 unit + 128 integration), 0 failures, 0 errors, 0 skipped. T-133 did not compile before the implementation |
| 2026-12-11 | dead-letter-content branch after merging main (PR 30) | `mvn verify -Dit.test=DeadLetterContentIT` and the chart tests | 192 unit + 2 integration run, 0 failures; chart passed |
| 2026-12-11 | dead-letter-content branch after merging main (PR 28) | `mvn verify -Dit.test=DeadLetterContentIT,SmbOnlyIT` and the chart tests | 193 unit + 4 integration run, 0 failures; chart: 24 run, 0 failures |
| 2026-12-11 | dead-letter-content branch after merging main (PR 33) | `mvn verify -Dit.test=DeadLetterContentIT,ApiTokenIT` and the chart tests | 195 unit + 7 integration run, 0 failures; chart: 25 run, 0 failures |
| 2026-12-11 | releases branch | `mvn verify` and `python3 -m unittest discover -s deploy/helm/omb/tests` | 314 run (189 unit + 125 integration), 0 failures, 0 errors, 0 skipped; chart: 23 run, 0 failures. T-129 to T-132 failed before `dev/release.sh` existed; T-117 failed before the git commit was added; T-133 failed before the chart change |
| 2026-12-11 | releases branch after merging `main` (PRs 27 and 29) | `mvn verify` and the chart tests | 317 run (191 unit + 126 integration), 0 failures, 0 errors, 0 skipped; chart: 23 run, 0 failures. The release tests were renumbered T-129 to T-133, because T-120 and T-121 came with PRs 27 and 29 |
| 2026-12-11 | releases branch after merging `main` (PR 30) | `mvn verify` (unit and integration tests in two runs, because the local Docker daemon stopped during the first) and the chart tests | 324 run (194 unit + 130 integration), 0 failures, 0 errors, 0 skipped; chart: 24 run, 0 failures. Release tests renumbered T-129 to T-133, because T-124 to T-128 came with PR 30 |
| 2026-12-11 | releases branch after merging `main` (PRs 28, 33, 34) | `mvn verify` and the chart tests | 338 run (199 unit + 139 integration), 0 failures, 0 errors, 0 skipped; chart: 26 run, 0 failures. Release tests renumbered T-139 to T-143, because T-129 to T-138 came with PRs 28, 33 and 34 |
| 2026-12-11 | security hardening branch (before merging PR 28 and 30; its tests were T-124 to T-143 then) | `mvn verify` and `python3 -m unittest discover -s deploy/helm/omb/tests` | 428 run (294 unit + 134 integration), 0 failures, 0 errors, 0 skipped; chart: 24 run, 0 failures. T-144 to T-146, T-163 and the warning case of T-159 failed or did not compile before their implementation; T-152 to T-154 were written together with it |
| 2026-12-11 | security hardening branch after merging main (PR 28, 30); its tests renumbered T-139 to T-158 | `mvn verify` and the chart tests | 439 run (299 unit + 140 integration), 0 failures, 0 errors, 0 skipped; chart: 26 run, 0 failures. T-158 failed before broker passwords got an empty default |
| 2026-12-11 | security hardening branch after merging main (PR 33, 34) | `mvn verify` and the chart tests | 450 run (303 unit + 147 integration), 0 failures, 0 errors, 0 skipped; chart passed. T-159 failed before the download was refused |
| 2026-12-11 | security hardening branch after merging main (PR 31, release 0.1.0); its tests renumbered T-144 to T-164 | `mvn verify` and the chart tests | 454 run (307 unit + 147 integration); 1 failure: `WebUiIT` (its version check from PR 31) read `/actuator/info` on the web port, now on the management port. After the fix `WebUiIT`, `ReleaseScriptTest` and the chart tests passed again with version 0.2.0 |
| 2026-12-11 | build and deployment hardening branch (on main after PR 32) | `mvn verify` and the chart tests | 458 run (307 unit + 151 integration), 0 failures, 0 errors, 0 skipped; chart passed. T-165 to T-169 failed before their changes; T-168 also caught a takeover bug (baseline at version 1 skipped the missing tables of a partial database) |
| 2026-12-11 | build and deployment hardening branch after merging main (PR 35), with the 0.2.0 release cut | `mvn verify`, the chart tests and `dev/release.sh check`, `pr-check`, `plan` | 458 run (307 unit + 151 integration), 0 failures, 0 errors, 0 skipped; chart passed; `plan` prints `release` |
| 2026-12-12 | SBOM fix branch (after the failed 0.2.0 release) | `mvn verify` and the chart tests; the dist commands of `release.yml` after a clean `mvn package` | 459 run (308 unit + 151 integration), 0 failures, 0 errors, 0 skipped; chart passed; the dist step produced `omb-0.2.0.jar`, `omb-0.2.0.cdx.json`, `omb-0.2.0.tgz` and `SHA256SUMS`. T-172 failed on a clean build before the fix |
| 2026-12-12 | release 0.2.0 branch (version back from 0.3.0, which skipped the unpublished 0.2.0) | `mvn test`, the chart and Ansible tests, `dev/release.sh check`, `pr-check`, `plan` | 315 unit tests, 0 failures; chart and Ansible tests passed; `plan` prints `release` for 0.2.0 |
| 2026-12-12 | Fail fast on a configuration folder (PR 45) | `mvn test`; image built from the branch, `docker run -v` of `config/dev-local.yml` from a folder without it and from the repository root | 321 run, 0 failures; from the wrong folder the container exits with code 1 and logs the folder message, from the root `ada` logs in, footer "Version 0.2.1". T-189 did not compile before the implementation |
| 2026-12-12 | Release 0.2.1 branch (Dependabot updates: `actions/download-artifact` 8.0.2, `bcpkix-jdk18on` 1.87) | `mvn verify` from a clean `target/`, the chart and Ansible tests, `dev/release.sh check`, `pr-check` and `plan` | 473 run (321 unit + 152 integration), 0 failures, 0 errors, 0 skipped; chart and Ansible tests passed; `plan` prints `release` |
| 2026-12-12 | Workflows without Docker Hub | `mvn test`, `actionlint` on both workflows, the `JDK_IMAGE` line of the workflows run locally, the anonymous ghcr.io manifest of `aquasecurity/trivy:0.77.0` | 323 run, 0 failures; actionlint clean; `JDK_IMAGE` resolves to `mirror.gcr.io/library/eclipse-temurin:21-jdk@sha256:a23dfdaf...`; ghcr.io serves Trivy 0.77.0 with the same index digest `sha256:6c905f47...` as Docker Hub. T-190 failed before the change |
| 2026-12-13 | htmx 4 migration | `mvn verify` from a clean `target/`; browser check of every htmx action with htmx 2.0.11 and 4.0.2 (see the manual live checks of the htmx 4 migration) | 480 run (328 unit + 152 integration), 0 failures, 0 errors, 0 skipped; all 21 browser checks pass with both versions after the button fix |
| 2026-12-13 | Argo CD live test branch (0.3.1) | `python3 -m unittest discover -s deploy/helm/omb/tests`, `python3 -m unittest discover -s deploy/ansible/tests`, `dev/release.sh check` | 57 chart tests passed (T-201 new: failed before `root-application.yaml` existed, passed after); 18 Ansible tests passed, 1 skipped; check passed |
| 2026-12-13 | Chart push retry branch (0.3.2) | `mvn test`, the chart and Ansible tests, `dev/release.sh check` and `pr-check` | 331 run, 0 failures (T-202 new: 2 of 3 failed before the retry, passed after); 57 chart tests passed; 18 Ansible tests passed, 1 skipped; checks passed |
| 2026-12-17 | Load test branch (0.3.6) | `python3 -m unittest discover -s dev/loadtest/tests`, the chart tests, `dev/release.sh check`; the live runs T-212 to T-214 | 17 checker tests passed (T-208 to T-211 new: all failed before `checker.py` had the functions); chart tests passed; check passed; live runs see the manual live checks of the load test |
| 2026-12-17 | Fixes of the memory leak and the SMB poll stop (0.3.6) | `mvn test -Dtest=SmbSourceUriTest,NamedConnectionRoutesTest,ServiceBusEndpointTest,BridgeRouteValidationTest`; `mvn verify` with `SmbDirectoryListingIT`, `ServiceBusDeadLetterStoreMemoryIT`, `ServiceBusDeadLetterIT`, `SharedServiceBusDeadLetterIT`, `SmbOnlyIT`, `SmbStableForIT`, `SmbRoundTripIT`, `SmbFileNameIT`, `RabbitMqToSmbBridgeIT`, `SmbToRabbitMqBridgeIT`, `ConfigReloadIT`; live run T-217 | All passed (27 unit tests, 25 integration tests). T-215 failed before the fix of the memory leak, T-216 before the SMB client settings; live run see T-217 |
| 2026-12-17 | Service Bus message given back on stop (0.3.6) | `mvn verify` with `ServiceBusStopReleaseIT`, `ServiceBusBridgeIT`; the full `mvn verify` in CI | 2 + 8 integration tests passed. T-218 failed before `ReleasingServiceBusComponent` (test without sessions) |
| 2026-12-18 | Daily `.done` folders and `done-retention` (0.3.7) | `mvn test -Dtest=SmbSourceUriTest,BridgeRouteValidationTest,ConfigCodecTest,DraftEditorTest,ConfigSchemaTest`; `mvn verify` with `DoneRetentionIT`, `SmbToRabbitMqBridgeIT`, `DeadLetterResendIT`; live run T-222 | 52 unit tests and 9 integration tests passed (T-219 to T-221 new); live run T-222 passed |
| 2026-12-18 | Documentation in Simplified Technical English (0.3.7) | `mvn test -Dtest=DocsStyleTest,DevSetupTest`. The full `mvn test`. A script that compares the code blocks, code spans and links of the old and new guides | 9 tests passed (T-223 to T-225 new; they failed before the rewrite). The script found no lost code block line, code span or link. The exceptions are the duplicate Helm commands, the incorrect `IBMMQ_QUEUE_MANAGER` and the links to the removed `docs/kubernetes-deployment.md` |
| 2026-12-18 | CHANGELOG in Simplified Technical English (0.3.7) | `mvn test` (also `DocsStyleTest`, `ReleaseScriptTest`); `dev/release.sh check` and `notes`; the script that compares code spans and links | 342 run, 0 failures (T-224 and T-225 failed on `CHANGELOG.md` before the rewrite); release script check passed; no code span or link lost |
| 2026-12-18 | Test catalog in Simplified Technical English (0.3.7) | `mvn test` (also `DocsStyleTest`, `DevSetupTest`); the script that compares code spans, code block lines and links | All tests passed (T-224 and T-225 failed on `docs/testing/test-catalog.md` before the rewrite: 246 long sentences, 30 words that STE does not approve); 0 of 2008 code spans, code block lines and links lost |
| 2026-12-18 | Workflow *Release notes* (0.3.7) | `mvn test` (also `UpdateReleaseNotesScriptTest`, `DocsStyleTest`); `dev/update-release-notes.sh --dry-run` against the real release pages | All tests passed (T-226 new; the script tests failed before the script existed); the dry run gives for each of the 10 pages the text that was prepared by hand |
| 2026-12-18 | Comments in STE (0.3.7) | `mvn test` (also `CommentStyleTest`, `DocsStyleTest`) | All 352 tests passed (T-227 to T-229 new; before the rewrite, the comment tests found 165 long sentences, 168 words that STE does not approve and 68 types or public methods without Javadoc) |
| 2026-12-18 | UI texts and messages in STE (0.3.7) | `mvn test` (also `UiTextStyleTest`); the web UI integration tests; the *Release notes* workflow on main | All tests passed (T-230 to T-232 new; before the rewrite, the test found 32 problems: 28 in messages of the code, 4 in the web UI); after the workflow run, the 10 release pages 0.1.0 to 0.3.6 are equal to the prepared texts |
| 2026-12-19 | Network fault test (0.3.8) | `python3 -m unittest discover -s dev/loadtest/tests`; `python3 -m unittest discover -s dev/netfault/tests` (also as root with `OMB_NETFAULT_LIVE=1` in `omb-e2e/rocky9-netfault`); `mvn test -Dtest=NetworkFaultVmVarsTest,DocsStyleTest,CommentStyleTest,LoopbackSetupTest,ReleaseScriptTest`; live run T-240 | 46 load test tests and 17 dry-run tests passed (T-233, T-235 to T-238 new; they failed before the code existed). Live tests: 5 passed, 2 skipped (the cloud kernel has no `sch_netem`). 3 VM variable tests passed (T-239). Live run T-240: no loss, no duplicates, 1 message out of order |
| 2026-12-19 | RabbitMQ order after a broken link (0.3.8) | `mvn verify` (all unit and integration tests); `python3 -m unittest discover -s deploy/helm/omb/tests`; live run T-245 | 363 unit tests and 162 integration tests passed. 58 chart tests passed. T-241 to T-244 new; they failed before the correction. Live run T-245 passed |

## Manual live checks (named RabbitMQ and IBM MQ connections)

Run against `docker compose up -d`, with a second RabbitMQ broker (`localhost:5682`, user `omb`) and a second IBM MQ queue manager `QM2` (`localhost(1424)`). The bridge ran in database mode with `config/dev-local.yml`, and `OMB_RABBITMQ_PARTNER_PASSWORD` / `OMB_IBMMQ_CENTRAL_PASSWORD` were set:

| Check | Expected | Result 2026-12-10 |
|---|---|---|
| Add RabbitMQ connection `partner` and IBM MQ connection `central` with the editor forms | Both listed next to the read-only `default` rows | Passed |
| Add route `qm1-to-partner` with the form, choosing connection `partner` for the target | Draft has `connection: partner`; endpoint shown as `rabbitmq:partner:partner.in` | Passed |
| *Test connections* with three routes | Every endpoint OK through its connection; `partner.late` (not yet created on the second broker) reported missing | Passed |
| Apply | Version 2 active, three routes added; overview shows `rabbitmq:partner UP` and `ibmmq:central UP`; readiness UP with `rabbitConnections.partner` and `ibmmqConnections.central` | Passed |
| Put a message on QM1 `DEV.QUEUE.3` | Arrives in `partner.in` on the second broker | Passed |
| Publish to `partner.orders` on the second broker | Arrives in `DEV.QUEUE.1` on QM2 | Passed |
| Put a message on QM2 `DEV.QUEUE.2` while `partner.late` is missing | Parked in `DEV.DEAD.LETTER.QUEUE` on QM2, listed in the web UI | Passed |
| Create `partner.late`, *Resend* | Message arrives in `partner.late`; QM2 dead-letter queue empty | Passed |
| Restart the bridge | Version 2 starts with both named connections | Passed |

## Manual live checks (TLS for RabbitMQ and IBM MQ)

Run against `docker compose up -d` plus `dev/tls/generate-certs.sh` and `docker compose --profile tls up -d`:

| Check | Expected | Result 2026-12-11 |
|---|---|---|
| Bridge with `config/dev-tls.yml` and `config/dev-local.yml` | Overview shows `rabbitmq:secure UP` and `ibmmq:secure UP`, both routes *Started*; log names `tls mutual` for RabbitMQ and `tls` for IBM MQ | Passed |
| Put a message on `DEV.QUEUE.1` of QM3 | Arrives in `tls.out` on the TLS broker (management UI) | Passed |
| Publish to `tls.in` on the TLS broker | `DEV.QUEUE.2` of QM3 has depth 1 | Passed |
| `/actuator/prometheus` | Three `omb_tls_certificate_expiry_seconds` rows (`ibmmq/secure/ca`, `rabbitmq/secure/ca`, `rabbitmq/secure/client`), about 825 days | Passed |
| Default connections over TLS with the environment variables the chart renders (`RABBITMQ_PORT=5671`, `OMB_RABBITMQ_TLS_CA`, `OMB_RABBITMQ_TLS_CERTIFICATE`, `OMB_RABBITMQ_TLS_PRIVATEKEY`, `IBMMQ_QMGR=QM3`, `OMB_IBMMQ_TLS_CA`, `OMB_IBMMQ_TLS_CIPHERSUITE`, `OMB_IBMMQ_TLS_PEERNAME`) | Readiness UP with `rabbit` and `jms`; metric rows for `rabbitmq/default` (ca and client) and `ibmmq/default`; log `Default RabbitMQ connection uses tls mutual` | Passed |


## Manual live checks (TLS in the editor)

Run with `docker compose --profile tls up -d` and the bridge in database mode seeded from
`config/dev-tls.yml` (`--omb.config.source=database --omb.config.seed-file=file:config/dev-tls.yml`),
signed in as `ada`. Screenshots in the project files under `omb/tls-editor/`.

| Check | Expected | Result 2026-12-11 |
|---|---|---|
| *Configuration* page | RabbitMQ and IBM MQ lists have a TLS column: `secure` shows `mutual TLS` / `TLS`, `default` shows `off` | Passed (01) |
| Edit RabbitMQ `secure` | TLS *on*, CA, client certificate and key filled, *Verify the host name* ticked, no cipher suite field | Passed (02) |
| Edit IBM MQ `secure`, then choose TLS *off* | Cipher suite `TLS_AES_256_GCM_SHA384` and peer name `CN=ibmmq-tls` shown; with *off* only the TLS selector stays visible | Passed (03, 04) |
| *Test connections* with a draft of broken connections: another CA, host `127.0.0.2`, no client certificate, TLS on port 5672, IBM MQ peer name `CN=other-qm`, IBM MQ with another CA | The working route is OK. Each broken endpoint shows its readable sentence: untrusted, host name, client certificate, no TLS on the port, reason 2398, untrusted | Passed (05) |

## Manual live checks (shared dead-letter queues)

Run with `docker compose --profile servicebus up -d --wait`, `dev/loopback-setup.sh` and the bridge with `config/loopback-test.yml`, signed in as `ada`. Screenshots in the project files under `omb/shared-dead-letters/`.

| Check | Expected | Result 2026-12-11 |
|---|---|---|
| `dev/loopback-setup.sh`, then `--verify` | Setup exit code 0 (creates `rabbit_dlq_DPCU2`), PASS for all three pairs | Passed |
| A message without headers published to `rabbit_dlq_DPCU2` by hand; exchange `rabbit_to_DPCU2` deleted and a file dropped into `smb_to_DPCU2`; share `smb_from_DPCU2` made read-only and a message published to `rabbit_from_DPCU2` | Both routes park one dead letter each in `rabbit_dlq_DPCU2` (3 messages in the queue) | Passed (01) |
| Dead-letter page of `DPCU2-smb-to-rabbit` | Only its own dead letter (`no exchange 'rabbit_to_DPCU2'`), "Shared with route `DPCU2-rabbit-to-smb`", "1 message in this queue belongs to none of these routes" | Passed (02) |
| Dead-letter page of `DPCU2-rabbit-to-smb` | Only its own dead letter (`STATUS_ACCESS_DENIED`), sharing note with the other route | Passed (03) |
| Dead-letter page of `DPCU1-ibm-to-smb` (own queue) | No sharing note | Passed (04) |
| Share repaired, *Resend* on `DPCU2-rabbit-to-smb` | The message arrives in `smb_from_DPCU2`; the page shows no dead letters; `DPCU2-smb-to-rabbit` still shows its own; the queue holds 2 messages (that one and the one put by hand) | Passed (05, 06) |

## Manual live checks (message errors)

Run with `docker compose up -d --wait`, and queue `DEV.LIVE.SMALL` with `MAXMSGL(1000)` on QM1. The bridge ran in database mode with two routes:

- `live-transform`: RabbitMQ `live.in` → `live.out`, transform `$simple{body.substring(5)}`, retry forever.
- `live-mq-size`: RabbitMQ `live.mq.in` → IBM MQ `DEV.LIVE.SMALL`, 5 retries from 10 s.

The two routes park dead letters in the shared RabbitMQ queue `live.dlq`. Signed in as `ada`. Screenshots are in the project files under `omb/message-errors/`.

| Check | Expected | Result 2026-12-11 |
|---|---|---|
| Publish `abc`, `1234567` to `live.in` and a 2000-byte message and `small` to `live.mq.in` | Within 4 s: `live.out` holds `67`, `DEV.LIVE.SMALL` holds 1 message, `live.dlq` holds 2 messages | Passed |
| Dead-letter page of `live-transform` | Only `abc`, marked *Message error, not retried*, "1 attempt", reason names the transform | Passed (01) |
| Dead-letter page of `live-mq-size` | Only the 2000-byte message, marked *Message error, not retried*, reason 2030 `MQRC_MSG_TOO_BIG_FOR_Q` | Passed (02) |
| Route form: enter `java.lang.NumberFormatException` in *Also park at once* and save to the draft | The draft contains `dead-letter-immediately-on` | Passed (03, 04) |
| Found during the check | The page said "1 attempts"; now "1 attempt" | Fixed |

## Manual live checks (web UI branding)

Run with `docker compose up -d --wait` and two bridges with `config/example-routes.yml` and `config/dev-local.yml`:

- One bridge without branding on port 8080.
- One bridge on port 8081 with `config/branding-example.yml` and the files of `dev/branding-example`. Its `font.family`, `font.regular` and `font.bold` use the Inter font (`@fontsource/inter`, regular and bold WOFF2, not part of the repository).

Chromium (Playwright) at 1280x800, light and dark color scheme, signed in as `ada`. Screenshots are in the project files under `omb/branding/`.

| Check | Expected | Result 2026-12-11 |
|---|---|---|
| Default login and overview | Look as before; footer "Version 0.1.0-SNAPSHOT"; favicon `/favicon.svg`; outlined *Stop* buttons | Passed (01, 02) |
| ACME login page | Logo on the navigation color, PROD badge, title, and welcome text in two lines. Red *Log in* button. Footer with text, 2 links, version and "Powered by" | Passed (03) |
| ACME overview and configuration | Logo only, PROD badge, `#1a1a1a` navigation bar with the red line from `custom.css`, page `#f7f7f7`, font Inter 400 and 700 loaded, tab title `[PROD] Overview · ACME Message Hub` | Passed (04, 08) |
| ACME and default in dark mode | Dark page; ACME keeps its navigation bar `#1a1a1a`, primary `#ff6b81`; default uses the built-in dark palette | Passed (05, 06, 07) |
| Browser console and network on all 8 pages | No errors, no failed requests | Passed |
| Start with `colors.primary=red` | Start fails: "omb.branding.colors.primary must be a color like #rrggbb, not 'red'" | Passed |
| Start with navigation `#999999` on `#777777` | Starts; one warning "Branding: omb.branding.colors.nav-text #999999 on omb.branding.colors.nav-background #777777 has a contrast of 1.6:1 ..." | Passed |
| Footer logo `group.svg` with alt text and link (added later the same day) | Logo directly after "ACME Corp · IT Operations", loaded. Alt and tooltip "Member of the Example Group", link `https://group.example/`. Readable in light and dark mode, no console errors | Passed (09) |
| Found during the check | In dark mode the built-in palette replaced the brand's navigation color; a white logo was invisible on the white login card; with a red brand color *Edit* and *Remove* looked alike; the contrast warning was repeated under `colors-dark` | Fixed (T-110, T-114 extended; login logo on the navigation color; outlined destructive buttons) |

## Manual live checks (security hardening)

Run with `docker compose up -d --wait` and the bridge in database mode (`config/dev-local.yml` plus `omb.config.source: database`, `omb.ui.hide-dead-letter-content: true`). The seed has:

- Route `live-orders`: RabbitMQ `live.in` to the missing queue `live.missing`, transform `${body.trim()}`, dead letters in `live.dlq`.
- A named RabbitMQ connection `partner` with `verify-hostname: false`.

Chromium (Playwright) at 1280x800. Screenshots are in the project files under `omb/security-hardening/`.

| Check | Expected | Result 2026-12-11 |
|---|---|---|
| `curl localhost:8081/actuator/health` without login, as `ada`, and `localhost:8080/actuator/health` as `ada` | `{"groups":[...],"status":"UP"}` only; components with details; 404 on the web port | Passed |
| `curl -I localhost:8080/login` | CSP, `Referrer-Policy: same-origin`, `Permissions-Policy`, `X-Frame-Options: DENY`, cookie `HttpOnly; SameSite=Lax` | Passed |
| 6 HTTP Basic calls as `ada` with a wrong password, then the right one | 401 five times, then 429 with `Retry-After: 900` | Passed |
| 5 wrong form logins as `otto`, then the right password | "Too many failed logins. Try again in 15 minutes." | Passed (01) |
| Overview as `ada` | Warning "TLS without host name check (`verify-hostname: false`): `rabbitmq:partner`" | Passed (02) |
| A message with an IBAN to `live.in`; dead-letter page | Parked as message error; "Content hidden (61 bytes), headers"; no IBAN in the page source | Passed (03) |
| Editor: transform `${env:OMB_DB_PASSWORD}`, Validate | Error "omb.routes[0].transform: ${env:OMB_DB_PASSWORD} is not allowed. ..." | Passed (04) |
| Test connections, then the audit log | `config.test` failed "3 checks, 1 failed: rabbitmq:live.missing", `dead-letter.view` "1 dead letter shown, content hidden", `login.locked` for `otto` and `ada` from 127.0.0.1 | Passed (05) |
| Application log | One `omb.audit` line per audit entry | Passed |
| Browser console on all pages, including htmx validation and connection test | No errors, no Content-Security-Policy violations | Passed |

## Manual live checks (OIDC groups)

Run with `docker compose --profile keycloak up -d --wait postgres rabbitmq samba keycloak` (dev realm with the new groups and users). The bridge ran with `config/dev-local.yml` and `config/dev-oidc.yml` without its `omb.ui.oidc` block. The role settings came from indexed environment variables, as the Helm chart sets them: `OMB_UI_OIDC_ROLESCLAIMS_0_=roles`, `..._1_=groups`, `OMB_UI_OIDC_OPERATORROLES_0_=omb-operator`, `..._1_=/IT/omb-operators`, `OMB_UI_OIDC_ADMINROLES_0_=omb-admin` and `OMB_UI_OIDC_VIEWERROLES_0_=omb-viewer`.

Chromium (Playwright). Screenshots are in the project files under `omb/oidc-groups/`.

| Check | Expected | Result 2026-12-11 |
|---|---|---|
| `gus` (no realm role, group `/IT/omb-operators`) logs in through Keycloak | Overview as `gus` with the role operator | Passed (01) |
| `pat` (only in `/Partners/omb-operators`) logs in through Keycloak | Refused with 403 (the existing error page, as for `nora`) | Passed (02) |
| `kate` (realm role `omb-operator`) logs in | Overview as operator: roles and groups work side by side | Passed (03) |
## Manual live checks (bridge without RabbitMQ and IBM MQ)

Run with only `docker compose up -d --wait postgres samba` (no RabbitMQ, no IBM MQ) and the bridge
with `config/example-smb-only.yml` and `config/dev-local.yml`. Screenshots in the project files under
`omb/optional-brokers/`.

| Check | Expected | Result 2026-12-11 |
|---|---|---|
| Readiness after the start | 200 `UP` with `db`, `rabbitConnections`, `ibmmqConnections`, `readinessState`; no `rabbit`, no `jms`; no RabbitMQ or IBM MQ line in the log | Passed (01) |
| Upload `order-42.xml` to `outbox` with `smbclient` | Within 6 s the file is in `archive` | Passed (02) |
| Editor as `ada` | Both `default` connections listed as switched off | Passed (03) |
| `POST /api/config/validate` and `/api/config/test` with a route on the default RabbitMQ connection | Refused: `omb.routes[0].source: uses the default RabbitMQ connection, which is switched off (omb.rabbitmq.enabled=false); name a connection under omb.rabbitmq.connections` | Passed |
| Start with `config/example-routes.yml` and `--omb.rabbitmq.enabled=false` | Start stops: `Cannot start with the configuration files: omb.routes[0].target: uses the default RabbitMQ connection, which is switched off (omb.rabbitmq.enabled=false)...` | Passed |
## Manual live checks (API bearer tokens)

Run with `docker compose up -d --wait postgres rabbitmq samba`, a Keycloak 26.4 on port 8181 with the test realm
`src/test/resources/keycloak/omb-api-realm.json`, and the bridge with `config/example-routes.yml`,
`config/dev-local.yml`, `issuer-uri=http://localhost:8181/realms/omb-api`, `audiences=omb-api` and
`omb.api.basic-auth=false`. Tokens with `curl` (client credentials). Transcript in the project files under
`omb/api-tokens/live-check.txt`, screenshot `omb/api-tokens/01-audit-log-token-client.png`.

| Check | Expected | Result 2026-12-11 |
|---|---|---|
| `omb-deploy` token: `GET /api/config` | 200 with the configuration | Passed |
| `omb-deploy` token: stop and start route `mq-to-rabbit` | 302; audit log shows `service-account-omb-deploy` with `route.stop` and `route.start`, no login entries | Passed (01) |
| `omb-monitor` token (viewer): `GET /api/config` | 403 | Passed |
| `other-app` token (admin role, audience `other-api`) | 401; one audit entry `bearer token`, "The aud claim is not valid", no token text | Passed (01) |
| `curl -u ada:ada-pass` with Basic switched off | 401 | Passed |
| Found during the check | A refused token also wrote a second entry "No AuthenticationProvider found for BearerTokenAuthenticationToken" from the login form's provider manager | Fixed (T-130 extended: such entries are skipped) |
## Manual live checks (dead-letter content)

Run with `docker compose up -d --wait postgres rabbitmq samba` and the bridge with `config/dev-local.yml`. The dead-letter endpoint of the route is the SMB directory `dlq-live`, with a 131-byte PDF and a JSON file with umlauts (uploaded with `smbclient`). Chromium (Playwright), signed in as `otto` (operator), then `ada`. Screenshots are in the project files under `omb/dead-letter-content/`.

| Check | Expected | Result 2026-12-11 |
|---|---|---|
| Dead-letter page | The PDF shows "Binary content, 131 bytes", the JSON its text; each has *Resend*, *Download*, *Delete* | Passed (01) |
| Content opened | PDF as hex dump with ASCII column (`%PDF-1.4`), JSON as readable text with `Müller GmbH` | Passed (02) |
| *Download* of the PDF | File `invoice-2026-0815.pdf`, byte-for-byte equal to the uploaded file; no console errors | Passed |
| Audit log as `ada` | `otto`, `dead-letter.download`, route and file name, "131 bytes" | Passed (03) |

## Manual live checks (releases)

Run on the releases branch with the steps of `.github/workflows/release.yml` that do not publish:

1. The packaging step as a script with `VERSION=0.1.0`.
2. `docker build` (linux/amd64 only). The arm64 build needs QEMU, and this environment cannot install it.
3. The image started with `docker compose up -d --wait`, `config/example-routes.yml` and `config/dev-local.yml`, signed in as `ada`.

Screenshots are in the project files under `omb/releases/`.

| Check | Expected | Result |
|---|---|---|
| Packaging | `dist/` holds `omb-0.1.0.jar`, `omb-0.1.0.tgz` (chart `version` and `appVersion` 0.1.0) and `SHA256SUMS` with both; the release notes are the CHANGELOG section of 0.1.0 plus the installation lines | Passed |
| Jar contents | `META-INF/build-info.properties` has `build.version=0.1.0`; `git.properties` has only branch, commit id, short id and commit time (no name, e-mail or host of the builder) | Passed |
| Image | Starts as `OmbApplication v0.1.0`, ready with the example routes | Passed |
| Footer | "Version 0.1.0 (<short commit>)" | Passed (01) |
| `/actuator/info` | `build.version` 0.1.0 and `git.commit.id` with the short commit | Passed (02) |
| Workflows | `actionlint` with `shellcheck` reports nothing; `dev/release.sh check` and `notes` also run with bash 3.2 and busybox | Passed |

## Manual live checks (supply chain)

Trivy 0.77.0 (`mirror.gcr.io/aquasec/trivy`, the digest pinned in the workflows) with
`--scanners vuln --severity HIGH,CRITICAL --ignore-unfixed --exit-code 1`, as the workflows run it.

| Check | Expected | Result 2026-12-11 |
|---|---|---|
| `rootfs` scan of `target/omb-0.2.0.jar` | No finding (proton-j is 0.35.0) | Passed; on `main` before this branch: CVE-2026-66274 (proton-j 0.34.1) |
| `image` scan of the image built from the Dockerfile (base pinned by digest) | No finding | Failed at first: CVE-2026-136270 (glibc 2.43-2ubuntu2.7, fixed in 2ubuntu2.8) in the base image, also in the newest `21-jre`; passed after the Dockerfile installs the security updates |
| `actionlint` on both workflows | No finding | Passed |

## Manual live checks (hardened image)

Image `omb:0.2.0` built from the new `Dockerfile` (base images through `mirror.gcr.io` with the same
digests, because Docker Hub answered 429). Screenshots in the project files under `omb/hardened-image/`.

| Check | Expected | Result 2026-12-11 |
|---|---|---|
| Trivy 0.77.0, image before and after (same jar) | Fewer findings | Before (Temurin 21 JRE on Ubuntu 26.04): 155 in 43 OS packages (4 HIGH, glibc CVE-2026-136270) and 8 others; after: 10 LOW/UNKNOWN in `libc6`, no HIGH or CRITICAL in the OS (01) |
| `trivy image --severity HIGH,CRITICAL --ignore-unfixed` | Only findings outside the base image | 1: `proton-j` 0.34.1 (CVE-2026-66274) in the jar, raised to 0.35.0 by PR 36 |
| Image size | Smaller | 669 MB before, 347 MB after |
| `e2e/kind-e2e.sh` with the new image | T-26 to T-30 pass | Passed |
| `e2e/kind-e2e-postgresql.sh` with the new image | T-171 to T-175 pass (JDBC with TLS to CloudNativePG's ECDSA certificates) | Passed |
| Docker, compose profiles `tls` and `servicebus`, container with `--user 1000680000:0` (a random id as on OpenShift), `--read-only`, `--cap-drop ALL`, no new privileges, `dev/loopback-setup.sh --verify` | IBM MQ, RabbitMQ and Service Bus loopbacks pass | DPCU1, DPCU2, DPCU3 passed; readiness `UP`; web UI as `ada` shows all six routes started, no console errors (02) |
| Same container with `config/dev-tls.yml` | IBM MQ with TLS 1.3 (`TLS_AES_256_GCM_SHA384`) and RabbitMQ with mutual TLS work | A message to `tls.in` arrived in `DEV.QUEUE.2` of QM3, a message put to QM3 `DEV.QUEUE.1` arrived in `tls.out` |
| Docker Hardened Images (`dhi/eclipse-temurin`) for comparison | Scan with Trivy | Not done: the registry `dhi.io` is not reachable from the build environment |
| After merging release 0.2.0 (PR 36: Flyway, proton-j 0.35.0), image `omb:0.3.0` | Trivy gate of the workflows (`--severity HIGH,CRITICAL --ignore-unfixed`) finds nothing; loopback passes | 0 findings; Flyway applied `v1`; DPCU1, DPCU2, DPCU3 passed (2026-12-12) |
| Seen during the check (also with the old image) | | The IBM MQ client cannot create its log file `mqjms.log` in the read-only `/app`, and tells this one time at the start. The messages are not affected |

## Manual live checks (htmx 4 migration)

Script `ui-check.js` (Playwright, in the project files under `omb/htmx4/`). It ran against the bridge with `config/example-routes.yml`, `config/dev-local.yml` and the compose stack (PostgreSQL, RabbitMQ, IBM MQ). It ran one time with htmx 2.0.11 (main) and one time with htmx 4.0.2.

| Check | Expected | htmx 2.0.11 | htmx 4.0.2 |
|---|---|---|---|
| Overview refresh every 5 seconds | Request answered, the overview stays in the page with its 4 routes | Passed | Passed |
| Add route, then Cancel | The route form opens in the workspace (fields of other endpoint types hidden by the settle handler), Cancel closes it | Passed | Passed |
| Edit the first route, Save to draft | Form of `mq-to-rabbit`, saving it unchanged closes the form without errors | Passed | Passed after the fix (before: empty "New route" form) |
| Edit SMB connection `local` | Form of `local` | Passed | Passed after the fix |
| Remove route `rabbit-to-files` | Row and draft text without the route | Passed | Passed after the fix (before: 400) |
| Format switch to JSON | Answered in the workspace (the example's plain SMB password makes it a refusal) | Passed | Passed |
| Validate, Test connections | `#result` filled, workspace kept; test answered 200 | Passed | Passed |
| Session ended (cookies cleared) | The next refresh gets 401 and the overview is not replaced | Passed | Passed |
| Console | No CSP or script errors | Passed (htmx 2 logs the 401 itself) | Passed |


## Manual live checks (load, soak and failure test)

Script `dev/loadtest/loadtest.py` (guide: `docs/testing/load-test.md`) with the DPCU loopback
setup, release 0.3.5 (`-Xmx512m`), on one cloud host with 4 vCPU. Reports and graphs are in the
project files under `omb/load-test/`.

### T-212 Soak test
- Command: `python3 dev/loadtest/loadtest.py --name soak --duration 60m` (1.16 messages per second for all pairs, a burst of 300 messages for each pair every 15 minutes, routes of `config/loopback-test.yml`).
- Expected: each message arrives one time, complete and in order; no dead letters; the memory of the bridge does not grow.
- 2026-12-17: passed. 6,695 messages, 0 lost, 0 duplicates, 0 out of order, 0 damaged, 0 dead letters. Heap in use below 82 MiB. RSS flat at approximately 438 MiB after 15 minutes. Peak 20 to 40 messages per second for each pair.
- Finding: the SMB source of DPCU2 did not read new files for 577 s and 806 s after two bursts, without a log line. The p95 latency of DPCU2 was 579 s.

### T-213 Failure test
- Command: `python3 dev/loadtest/loadtest.py --name failures --duration 47m --failures dev/loadtest/failures-all.txt --config file:config/loopback-test.yml,file:dev/loadtest/routes-retry-forever.yml,file:config/dev-local.yml`.
- Expected: the test kills, pauses or restarts RabbitMQ, IBM MQ, the Service Bus emulator, PostgreSQL, Samba and the bridge. After each step, all messages arrive one time, complete and in order. There are no dead letters.
- 2026-12-17: 5,847 messages, 0 lost, 0 duplicates, 0 damaged, 0 dead letters. 1 message out of order: the bridge received Service Bus message 871 while it stopped (SIGTERM). The lock held the message back for 60 s, while the new bridge delivered 872 to 886. 0.3.6 has the fix (T-218).

### T-214 API and web UI under load
- Commands, at the same time:
  - `loadtest.py --name api --duration 20m --burst-every 5m` with `dev/loadtest/api-load.yml` (database mode, bearer tokens from Keycloak).
  - `python3 dev/loadtest/apiload.py --duration 900`: 20 web UI users, 5 bearer-token clients, and a configuration change every 60 s. IBM MQ refuses puts for 30 s, and an operator resends the dead letters.
- Expected: no request fails; the configuration changes and the resends lose and duplicate no message; only the resent messages arrive out of order.
- 2026-12-17: passed.
  - 27,557 requests (30.6 per second), 0 errors. p95 below 0.4 s for all pages. p99 of `GET /` 5.2 s (max 10.4 s).
  - 11 configuration changes applied. One `PUT` took 11 s.
  - 3 dead letters resent. They were the only 3 messages out of order.
  - 4,045 messages, 0 lost, 0 duplicates. Heap in use up to 376 MiB, RSS up to 904 MiB.
- Finding: a memory leak. A second run had the same web load. In this run, the heap after a full garbage collection grew from 71 MiB to 352 MiB in 16 minutes. A class histogram showed 1,249 AMQP connections (`TransportImpl`) in memory. There was one for each view of the dead-letter page of a Service Bus route. `ServiceBusDeadLetterStore` made a new client for each call.
- Finding: in the same run, the poll of the SMB route of DPCU1 stopped for more than 10 minutes. All thread dumps show its scheduler thread idle, while `smbclient` shows the waiting files.

### T-217 Verification run of the fixes for the memory leak and the SMB poll stop
- Commands: `loadtest.py --name fix2 --duration 30m --burst-every 5m --drain-idle 2m` with `dev/loadtest/api-load.yml` and Camel poll logging at TRACE, and at the same time `apiload.py --duration 1680 --apply-every 0 --dlq-after -1`. The run `fix1` before it had the same settings and only the fix of the memory leak (T-215).
- Expected: each message arrives one time, complete and in order. No SMB source processes a file that it already moved. The heap does not grow.
- 2026-12-17, run `fix1` (memory leak fixed, directory leases on):
  - Heap after a full garbage collection: 97 MiB after 25 minutes (was 352 MiB). 4 AMQP connections in memory (was 1,249).
  - The SMB sources processed files that they had already moved 181 times. Each time, there was a read-lock timeout of 11 s (180 timeouts).
  - DPCU2: max latency 649 s.
  - DPCU3: from the 21st minute, the source only went through old entries. 512 files stayed in `smb_to_DPCU3` at the end of the run. They were not lost: the next run moved them.
- 2026-12-17, run `fix2` (both fixes): passed. 6,514 messages, 0 lost, 0 duplicates, 0 out of order, 0 damaged, 0 dead letters; the 512 files of `fix1` also arrived. 0 files processed after they were moved, 0 read-lock timeouts. Max latency 47 to 50 s for all pairs (in the bursts of 300 files every 5 minutes). Heap in use below 103 MiB, RSS flat at about 585 MiB. 52,157 web and API requests, 0 errors; p99 of `GET /` 841 ms (5.2 s in T-214).


### T-222 Burst test with folders for each day in .done
- Command: `loadtest.py --name daily --duration 40m --burst-every 5m --drain-idle 2m --jar target/omb-0.3.7.jar --java-opts=-Xmx512m` (bursts of 300 files for each pair, no API load). Each source `.done` had about 27,000 files from the runs before, directly in `.done`.
- Expected: no loss, duplicates or order errors. The time for a burst stays far below the 42 to 88 s of the long soak test of 0.3.6 (T-219).
- 2026-12-18: passed.
  - 9,003 messages, 0 lost, 0 duplicates, 0 out of order, 0 damaged, 0 dead letters, 0 read-lock timeouts, 0 errors.
  - Slowest file of each burst: 4 to 16 s. With 0.3.6, the same bursts took 47 to 50 s (fix2 of T-217).
  - p50 3.6 to 5.9 s, p95 11.6 to 13.9 s.
  - The burst time still grows with the files in the folder of the day: 2,500 to 3,000 for each source after 40 minutes. At this rate, one pair moves approximately 108,000 files in a day. This is 10 times the expected volume of 10,000 messages a day.

### T-223 to T-225 Style and links of the guides
- Class: `dev.DocsStyleTest` (4 tests). The guides are the files in `STE_GUIDES`:
  - `README.md`, `docs/start-dev.md`, `docs/installation-guide.md`, `docs/administration-guide.md`, `docs/configuration-reference.md` and `docs/releasing.md`.
  - The two ADRs, `docs/testing/rhel-vm.md`, `docs/testing/load-test.md` and `deploy/ansible/README.md`.
  - From 0.3.7: `deploy/ansible/CHANGELOG.md`, `CHANGELOG.md` and `docs/testing/test-catalog.md`.
- The checks look only at prose. They do not check fenced code blocks, table rows, headings and HTML comments. An inline code span counts as one word.
- T-223: each relative link in each Markdown file of the repository goes to a file that exists. Each `#anchor` goes to a heading of the target file (GitHub anchor rules).
- T-224: no sentence of a guide has more than 25 words (the STE limit for descriptive sentences).
- T-225: the guides do not use the words `e.g.`, `i.e.`, `etc.`, `once`, `would`, `should`, `could`, `may`, `might`, `just`, `simply`, `please`, `via`, `utilize` and `in order to`. STE does not approve these words, or replaces them with simpler words. Parts of words with a hyphen, such as `at-least-once`, do not count.
- A fourth test makes sure that the sentence splitter finds a long sentence. It also makes sure that the splitter ignores code blocks, table rows, headings and code spans, and that the word check finds `e.g.` and `once`.
- CHANGELOG (2026-12-18): with `CHANGELOG.md` in the list, the tests failed. They found 115 sentences with more than 25 words and 24 words that STE does not approve. After the rewrite, they passed.
- Test catalog (2026-12-18): with `docs/testing/test-catalog.md` in the list, the tests failed. They found 246 sentences with more than 25 words and 30 words that STE does not approve. After the rewrite, they passed.
- First run (2026-12-18): the tests failed, because the new guides did not exist. With the README of 0.3.6, the tests found 88 sentences with more than 25 words. They also found 45 words that STE does not approve and one broken link.

### T-226 The release pages get the current CHANGELOG text
- Class: `dev.UpdateReleaseNotesScriptTest` (6 tests). A fake `gh` is first on the PATH. It gives the release bodies from files and records each PATCH.
- Expected:
  - The page of 0.3.6 gets the current output of `dev/release.sh notes 0.3.6`, then a blank line and the old `### Installation` block. The old notes are gone. The script shows `0.3.6: updated`.
  - A page that already has the current text gets no PATCH. The script shows `0.3.6: no change`.
  - `--dry-run` shows the differences (`diff -u`) and sends no PATCH.
  - Without versions, the script uses each released version of `CHANGELOG.md`. A page without an Installation block gets only the notes. A version without a page shows `0.3.5: no release page`.
  - A version without a CHANGELOG section (`9.9.9`) stops the script with exit code 1, before any PATCH.
  - `.github/workflows/release-notes.yml` runs only by hand (`workflow_dispatch`), has `contents: write`, and gives `GH_TOKEN` and `--dry-run` to the script. Each action is pinned to a commit SHA.
- First run (2026-12-18): the 5 script tests failed, because the script did not exist. After the implementation, all 6 tests passed.
- Live check (2026-12-18, read only): a dry run against the real release pages. It showed a change for each of the 10 versions 0.1.0 to 0.3.6. The new text of each page is equal to the text that was prepared by hand from the old pages.

### T-227 to T-229 The comments are in Simplified Technical English
- Class: `dev.CommentStyleTest` (4 tests). The test reads the comments in `src`, `dev`, `e2e`, `deploy`, `config`, `.github`, the Dockerfile and `docker-compose.yml`. It ignores code spans, code examples and Javadoc tags such as `@see`.
- Expected:
  - T-227: each sentence of a comment has 25 words or fewer.
  - T-228: the comments do not use the words that STE does not approve. The list is the same as in `DocsStyleTest`.
  - T-229: each type and each public or protected method of the main code has a Javadoc comment. Methods with `@Override` and constructors are not included.
  - A self-test makes sure that the test finds the text of line comments, block comments, Javadoc and HTML comments.
- First run (2026-12-18): the test found 165 long sentences, 168 words that STE does not approve and 68 types or public methods without Javadoc. After the rewrite, all 4 tests passed.

### T-230 to T-232 The texts for users and operators are in Simplified Technical English
- Class: `dev.UiTextStyleTest` (4 tests). The rules are the same as in `DocsStyleTest`: 25 words or fewer in each sentence, and no words that STE does not approve.
- Expected:
  - T-230: the visible texts of the templates in `src/main/resources/templates` follow the rules. This includes the texts in `title`, `placeholder`, `aria-label`, `alt` and the confirm attributes, and the quoted texts in Thymeleaf attributes.
  - T-231: the messages in the main code follow the rules. These are the string literals with prose, for example errors, log messages and metric descriptions. The test joins literals that the code joins with `+`. SQL is not included.
  - T-232: the notes of the Helm chart (`deploy/helm/omb/templates/NOTES.txt`) follow the rules.
  - A self-test makes sure that the readers find the texts, and that a `//` in a string is not read as a comment.
- First run (2026-12-18): the test found 32 problems, 28 in messages of the code and 4 in the web UI. The first version of the test removed `//omb)` from a string as a comment, and thus did not see one more message. After the fix of the test and the rewrite, all 4 tests passed.

## Network fault test

The guide is `docs/testing/network-fault-test.md`.

### T-233 The fault helper makes the correct commands (dry run)
- Script: `dev/netfault/tests/test_netfault.py`, class `DryRunTest` (17 tests). Run with `python3 -m unittest discover -s dev/netfault/tests`. It needs only bash. `OMB_NETFAULT_DRY_RUN=1` shows the commands of `dev/netfault/omb-netfault.sh`.
- Expected:
  - `setup` makes an IFB device and an HTB queue on the network card and on the IFB device. Each link has a class and a netem queue there. Only the packets from the broker host go to the IFB device. A filter for each link sends its port to its class. The nftables table has a chain for each link and no rule of its own. The second `apply` does not make the setup again.
  - `delay` changes only the outgoing netem queue of the link. `loss` and `rate` change both directions.
  - `cut` adds two `drop` rules for the port of the link. `reject` adds two rules with a TCP reset. The rule for the packets from the broker host does not stop the reset.
  - `flap` starts a loop in the background. Each fault starts a clear job after its length plus 60 seconds (`OMB_NETFAULT_GRACE`).
  - A new fault on a link removes the old fault first. `all` applies the fault to each link. `clear` stops the loop, removes the rules and resets the queues. It stops the clear job as the last step.
  - `status` shows the active faults. `check` shows `netem: ok`. `teardown` removes the queues, the IFB device and the table.
  - An unknown link, fault or value, a wrong length and a missing value stop the script with exit code 2. `/etc/omb-netfault.conf` sets the host and the links.
- First run: all tests failed, because the script did not exist.

### T-234 Real faults block, slow down and restore a link (live)
- Script: `dev/netfault/tests/test_netfault.py`, class `LiveTest` (7 tests). It runs only as root with `OMB_NETFAULT_LIVE=1`, for example in a privileged container of `dev/netfault/Dockerfile.rocky9`. An echo server runs in a network namespace on two ports.
- Expected: a cut stops new connections and an open connection, and the other link stays healthy. After `clear`, the link works again. A reject refuses a connection in less than 1 s. A delay of 300 ms slows down only its link. `loss` and `rate` are set in both directions. A flapping link goes down and up. A fault ends by itself after its length and the grace time. The helper reads `/etc/omb-netfault.conf` also when no `OMB_NETFAULT_` variable is set.
- 2026-12-19 (Rocky Linux 9 container on the cloud host): 5 passed. The tests of delay, loss and rate were skipped, because the kernel of the host has no `sch_netem`. Run them in the VM before the long run.
- Findings during the work: a reject did not refuse connections at first, because the input rule stopped the reset of the output rule. Without `OMB_NETFAULT_` variables, the helper failed on the read-only variable `BASHOPTS`. Both are corrected.

### T-235 The fault timetable is random, repeatable and keeps its rules
- Script: `dev/loadtest/tests/test_faultplan.py` (10 tests).
- Expected: the same seed gives the same timetable, another seed a different one. A 12-hour timetable has 6 delay, 5 loss, 3 rate, 4 flap, 6 cut, 2 reject, 3 broker and 1 bridge faults. No fault starts in the first 30 minutes, and no fault is active in the last 60 minutes. Between two faults, there are at least 10 minutes. Lengths and values stay in their ranges. About one network fault in five hits all links. There are 8 to 12 bursts of 100 to 500 messages, and at least two fall into a fault. The text has one line for each step in time order. Too many faults for the length stop the generator. A short run takes its own mix.
- First run: all tests failed, because `faultplan.py` did not exist.

### T-236 The load test runs network faults on the bridge host
- Script: `dev/loadtest/tests/test_network_faults.py`, classes `PlanParserTest` and `FaultStepTest` (11 tests). A fake runner records the commands.
- Expected: the failure plan has network faults with values, bursts and the old steps. Wrong lines stop the test. The generated timetable can be read. The bursts of the plan join the traffic. A network fault calls `omb-netfault apply`, waits for its length and calls `omb-netfault clear`. Each fault gets a row in `faults.csv`. A failed helper is recorded. The bridge in the VM is restarted, killed and stopped with `systemctl`. The end of the run clears all links. `--vm` uses SSH with `sudo`, and `--fault-cmd` uses the given command.
- First run: all tests failed, because the functions did not exist.

### T-237 A run that stops early still gives a summary
- Script: `dev/loadtest/tests/test_network_faults.py`, class `PartialRunTest` (2 tests).
- Expected: `checker.summary_from_files` makes the summary from `sent.csv` and `received.csv`, with `partial` set. Lost messages, duplicates and latency are correct. Messages sent in the last 5 minutes before the stop are in flight, not lost.
- First run: the tests failed, because the function did not exist.

### T-238 Recovery time after each fault and the errors of the bridge
- Script: `dev/loadtest/tests/test_network_faults.py`, classes `RecoveryTest` and `LogSummaryTest` (6 tests).
- Expected: a fault on the IBM MQ, RabbitMQ or Service Bus link hits only its pair. Samba, the bridge and all links hit all pairs. The recovery is the time from the end of the fault until all messages sent up to the end arrived (0 if nothing waited). A missing message makes the recovery incomplete. The summary gives the median and the maximum for each pair and fault. The warnings and errors of the bridge log are counted by level, route and exception.
- First run: the tests failed, because the functions did not exist.

### T-239 The Ansible variables of the test VM agree with the loopback setup
- Class: `dev.NetworkFaultVmVarsTest` (3 tests).
- Expected: the configuration in `dev/netfault/omb-vm-vars.yml` is valid and passes the rules of the editor. All SMB connections go to the broker host on port 1445. The routes are equal to `dev/loadtest/routes-retry-forever.yml` and have no `max-redeliveries`. RabbitMQ, IBM MQ and Service Bus use the broker host. Each `${NAME}` of the configuration has a secret. The database is a container, automatic updates are off, and the management port is open for the load test.
- First run: written after the variables. A copy with `max-redeliveries: 3` and port 445 made two tests fail.

### T-240 Network fault run of 60 minutes with the bridge in a Rocky Linux 9 container
- Setup: `dev/netfault/container-vm.sh 0.3.7`. The role `omb_rhel` installed the image 0.3.7 and PostgreSQL with Podman in a systemd container. The brokers ran in Docker on the same host.
- Command: `python3 dev/loadtest/loadtest.py --name network-60m --duration 60m --burst-every 0 --failures dev/netfault/plan-container-60m.txt --fault-cmd "docker exec omb-vm" --bridge-url http://172.17.0.2:8081`.
- Faults: cuts of 3 to 5 minutes on each link and on all links, a reject and two flapping links. Also an IBM MQ kill and a restart of the bridge. The host kernel has no netem, thus the run had no delay, loss or rate faults.
- 2026-12-19: 5,495 messages. 0 lost, 0 duplicates, 0 damaged, 0 dead letters. All 18 recoveries were in 50 s or less. The heap in use stayed below 120 MiB.
- Finding (corrected in 0.3.8): 1 message of DPCU2 (RabbitMQ) arrived out of order. The test wrote message 802 0.3 s before the reject of the RabbitMQ link started. Its publish failed with "Connection reset", and the route tried it again each 10 s. 2 minutes later, the link came back. Messages 803 to 850 arrived 8 s before message 802. Cause found later: RabbitMQ kept the consumer of the dead connection and gave it message 802 (see T-243 and T-245). Corrected in 0.3.8 (#70).

## RabbitMQ order after a broken link

These tests show that a RabbitMQ message keeps its order after a broken link. Before the correction, RabbitMQ kept the consumer of the dead connection until the heartbeat timeout. It gave that consumer the first message after the bridge connected again. That message arrived only after the timeout, behind newer messages.

### T-241 RabbitMQ sources use an exclusive consumer
- Class: `bridge.RabbitMqConsumerSettingsTest` (test `rabbitSourcesUseAnExclusiveConsumer`).
- Expected: the source URI of a RabbitMQ queue has `exclusive=true` and `prefetchCount=1`, on the default connection and on a named connection.
- First run: failed before the code existed.

### T-242 RabbitMQ connections ask for a heartbeat timeout of 15 seconds
- Class: `bridge.RabbitMqConsumerSettingsTest` (3 tests).
- Expected: a named connection asks for 15 seconds by default and for the configured value (`spring.rabbitmq.requested-heartbeat`, set by `OMB_RABBITMQ_HEARTBEAT`). `application.yml` gives the default connection the same setting.
- First run: failed before the code existed.

### T-243 The bridge waits for a stale consumer and keeps the order
- Class: `bridge.RabbitMqStaleConsumerIT`.
- Steps: a second client consumes the source queue before the bridge starts. It takes `message-0` and does not acknowledge it, like the consumer of a dead connection. The test sends `message-1` to `message-9`. After 8 s, the test closes the second client.
- Expected: while the second client holds `message-0`, the bridge takes no message. After the close, the target gets `message-0` to `message-9` in this order.
- First run: failed before the correction. The bridge forwarded `message-1` while `message-0` was held.

### T-244 The Helm value `rabbitmq.heartbeat` reaches all RabbitMQ connections
- Class: `deploy/helm/omb/tests/test_chart.py` (test `test_rabbitmq_heartbeat_reaches_all_rabbitmq_connections`).
- Expected: the pod gets `OMB_RABBITMQ_HEARTBEAT` with `15s` by default and with the value of `rabbitmq.heartbeat`. The variable is also set when the default RabbitMQ connection is off.
- First run: failed before the template had the variable.

### T-245 Reject run of 12 minutes: RabbitMQ keeps the order
- Setup: `dev/netfault/container-vm.sh`, then the bridge of this change in the Rocky Linux 9 container. The brokers ran in Docker on the same host.
- Command: `python3 dev/loadtest/loadtest.py --name reject-fix --duration 12m --burst-every 0 --failures dev/netfault/plan-rabbitmq-reject.txt --fault-cmd "docker exec omb-vm" --bridge-url http://172.17.0.2:8081`. A script read the consumers of `rabbit_from_DPCU2` each 3 s.
- Before the correction (0.3.8 from main, 2026-12-19): 829 messages, 0 lost, 0 duplicates. But 1 message of DPCU2 was out of order after the first reject. For 20 s, the queue had 2 consumers and 1 message that was not acknowledged. The message arrived when RabbitMQ closed the old connection, 28 s after the reject ended.
- After the correction (2026-12-19): 829 messages. 0 lost, 0 duplicates, 0 out of order. The run passed. With the heartbeat of 15 s, RabbitMQ removed the old consumer during each reject. The queue never had 2 consumers. Each recovery took 8 to 9 s (before: up to 28.5 s).

### T-246 The fault helper works with systemd and `sudo` on Rocky Linux
- Classes: `test_netfault.DryRunTest` (test `test_systemd_jobs_get_all_settings_and_start_the_script_with_bash`) and `test_network_faults.FaultStepTest` (test `test_helper_is_called_with_its_full_path`).
- Expected: each background job of the helper is a transient systemd unit with all `OMB_NETFAULT_*` settings of the caller. `/bin/bash` starts the script. The load test calls the helper as `/usr/local/sbin/omb-netfault`.
- First run: both tests failed before the correction. On the CIS Rocky Linux 9 VM of the product owner, the live tests of flap and of the automatic end failed. Also `sudo omb-netfault` gave "command not found". The same flap test failed in the systemd container `omb-vm`. After the correction, all 25 tests of the helper passed there (2 skipped: no netem).

### T-247 The loopback setup waits for the IBM MQ queue manager
- Class: `dev.LoopbackSetupTest` (tests `scriptCreatesTheIbmMqQueuesTheAliasAndTheAuthorities` and `scriptCreatesEverySmbShareThatTheConfigUses`).
- Expected: the dry run waits for queue manager QM1 before the MQSC commands. `smbcontrol` gets `--configfile=/etc/samba.conf`.
- First run: both tests failed before the correction. The product owner saw `AMQ8146E` and the Samba warning on the Mac, right after `docker compose up`. Live check after the correction: the script ran right after a restart of the IBM MQ and Samba containers. It waited for QM1, made all objects and showed no Samba warning.

### T-248 The check run of the guide gets a timetable, and an empty timetable is refused
- Classes: `test_faultplan.FaultPlanTest` (tests `test_the_check_run_of_the_guide_fits_with_a_maximum_length` and `test_maximum_length_caps_each_fault`) and `test_network_faults.EmptyPlanTest`.
- Expected: the command of the 20-minute check run in `docs/testing/network-fault-test.md` makes 3 faults of 2 minutes or less. `--max-length` caps each network fault. The load test refuses a timetable without steps.
- First run: all three tests failed before the correction. On the Mac of the product owner, the old command wrote no timetable, and the check run started without faults.

### T-249 The loopback shares do not need extended attributes
- Class: `dev.LoopbackSetupTest` (test `scriptCreatesEverySmbShareThatTheConfigUses`).
- Expected: each loopback share has `vfs objects =` (empty), `ea support = no` and `store dos attributes = no`. The script writes each share again and does not duplicate it.
- First run: failed before the correction. On the Mac of the product owner (Docker Desktop with VirtioFS), the load test got `STATUS_NOT_SUPPORTED` for each new file. Live check in the cloud after the correction: two runs of the script gave one block for each share, and `smbclient put` worked. A 2-minute load test with the bridge in `omb-vm` passed.

### T-250 An SMB source measures stable-for with the timer of the bridge
- Class: `bridge.StableForReadLockTest`.
- Expected: a new or changed file waits for `stable-for` on the timer of the bridge. A file time that is 3 hours ahead or behind has no effect. A change of size or time starts the wait again. A file that Camel skips keeps its wait. The bridge forgets a file after the move, after a failure and after 10 minutes without a look.
- First run: the class did not exist before the correction. The 12-hour network fault test on the Mac of the product owner failed: the clock of the VM was 3.4 hours behind the Mac. Each file waited until the clock of the VM caught up. The median delay was 3.2 hours, and it agreed with the clock difference for each hour.
- Integration tests: `SmbStableForIT`, `SmbToRabbitMqBridgeIT`, `SmbDirectoryListingIT`, `SmbOnlyIT`, `DoneRetentionIT`, `GuaranteedDeliveryIT` and `DuplicateDetectionIT` pass with real Samba. The first version of the read lock forgot a file when Camel skipped it. Then these tests failed, because no file was read.
- Live check (2026-12-20): the bridge ran with its clock 3 hours behind (`faketime -3h`), with the loopback containers. Three new files in `smb_to_DPCU2`: 0.3.8 delivered none in 120 s, and the files stayed in the source. The corrected bridge delivered all three in 10 s. It also logged the clock warning with `+10799 s`, and the gauge showed 10,800 s.

### T-251 An SMB source uses the read lock of the bridge
- Class: `bridge.SmbSourceUriTest` (test `usesTheReadLockOfTheBridgeAndNoFileAge`).
- Expected: the endpoint of an SMB source has `exclusiveReadLockStrategy=#ombStableFor-<route>` and no `readLock=changed` or `readLockMinAge`.
- First run: failed before the correction.

### T-252 The bridge compares its clock with each SMB file server
- Classes: `bridge.SmbClockCheckTest`, `bridge.SmbStableForIT` (test `theClockCheckReadsTheTimeOfTheSambaServer`) and the chart test `test_smb_clock_alert_fires_for_a_difference_over_the_configured_seconds`.
- Expected: the gauge `omb_smb_clock_offset_seconds` shows the server time minus the bridge time. A difference of more than 60 s gives a warning with the hint to use NTP. An unreachable server has no value. A removed connection loses its gauge. With the real Samba container, the difference is less than 5 s. The chart alert `OmbSmbClockOffset` uses `metrics.prometheusRule.smbClockOffsetSeconds` (default 60).
- First run: the classes and the alert did not exist before the correction.

### T-253 The load test refuses a bridge host with a wrong clock
- Class: `test_network_faults.ClockCheckTest`.
- Expected: the load test reads the clock of the bridge host with `date +%s.%N`. It stops when the difference to the computer of the test is more than 2 s. The message tells the user to run `chronyc makestep`.
- First run: failed before the correction.


## Duplicates after a broken RabbitMQ link

### T-254 The duplicate key uses the source message id header as fallback
- Class: `bridge.SourceMessageIdsTest`.
- Expected: the key is the IBM MQ, RabbitMQ or Service Bus message id. A RabbitMQ message without `message_id` uses the header `omb-source-message-id`. An empty header has no effect. A file uses name, time and size. A message without an id uses the id of its exchange: a retry has the same key, a new message does not. A key of more than 100 characters becomes a SHA-256 hash.
- First run: the class did not exist before the correction.

### T-255 Each message to RabbitMQ has a fixed message id
- Class: `bridge.ReliableRabbitSenderTest`.
- Expected: the AMQP `message_id` and the header `omb-source-message-id` are the key of T-254, for example the JMS message id or the file key. Two sends of the same exchange have the same id.
- First run: the test did not compile before the correction. Before, the bridge sent no `message_id`. In the second 12-hour network fault test on the Mac of the product owner, 8 messages of DPCU2 arrived two or three times. All came during the cut and the flapping link of RabbitMQ.

### T-256 A RabbitMQ message with only the header is delivered one time
- Class: `bridge.DuplicateDetectionIT` (test `aMessageWithoutIdButWithTheSourceMessageIdHeaderIsDeliveredOnlyOnce`).
- Expected: two RabbitMQ messages without `message_id`, but with the same `omb-source-message-id`, give one IBM MQ message. Messages without id and without header are still never duplicates.
- First run: passed after the correction. The other tests of `DuplicateDetectionIT` and `ServiceBusBridgeIT` still pass.

### T-259 Live check: no duplicates with RabbitMQ link faults
- Manual: a 20-minute load test with the bridge in the Rocky 9 container `omb-vm`. The RabbitMQ link had a cut of 120 s, a flap for 180 s, a reject of 60 s and a flap for 120 s. Each fault had a burst of 200 messages for each pair.
- Expected: no lost, duplicate or out-of-order messages. The duplicate table has the file key for each message of the route `DPCU2-rabbit-to-smb`, not `no-id:`. Files go to `.done/<day>/<hour>`.
- Result (2026-12-21): passed. 6,077 messages (DPCU2: 1,957), 0 lost, 0 duplicates, 0 out of order. All 1,957 keys of `DPCU2-rabbit-to-smb` were file keys. The files went to `.done/2026-12-21/11` and `.done/2026-12-21/12`.

## Hourly folders under .done

### T-257 An SMB source moves a delivered file to a folder for the hour
- Classes: `bridge.SmbSourceUriTest` (test `movesDeliveredFilesToAFolderForEachHourOfTheDay`), `bridge.DoneRetentionIT`, `bridge.SmbToRabbitMqBridgeIT`, `deadletter.DeadLetterResendIT`.
- Expected: the endpoint has `move=.done/${date:now:yyyy-MM-dd/HH}/${file:name}`. With real Samba, a delivered file is in `.done/<today>/<hour>`. The retention deletes a day folder with its hour folders and counts their files.
- First run: `SmbSourceUriTest` failed before the correction. In the second 12-hour network fault test, a route read 0.2 files per second with more than 13,000 files in the day folder. With an empty folder, it read 2.9 files per second.

## Load test report

### T-258 The memory chart shows a gap while a container is down
- Class: `test_checker.ContainerMemoryTest`.
- Expected: a container with 0 bytes or no value in `docker stats`, or a missing container, gives no point. The line of the chart has a gap there. Samples without container data are left out.
- First run: failed before the correction. Before, a stopped container showed 0 MiB. Check: the report of the 60-minute cloud run shows a gap for IBM MQ after `kill ibmmq`.

## Test lab installer

The tests are in `dev/testlab/tests`. Run them with `python3 -m unittest discover -s dev/testlab/tests`.
The tests of the installer use a fake command runner. They need no SSH, Docker or Ansible.

### T-260 A profile names the bridge host and the broker host
- Class: `test_testlab.ProfileTest`.
- Expected: three profiles load with the correct values: SSH bridge with local brokers, SSH bridge with a broker VM, and a container bridge. A container needs no `sudo` password. The broker VM reaches the bridge over SSH with `bridge.address` when `ssh-from-brokers` is not set. The installer refuses these profiles and tells the reason: no bridge or broker address, both `ssh` and `container`, a wrong `become` value, an unknown key. The installer looks for a profile name first in `~/.omb-testlab/`, then in `dev/testlab/profiles/`. The three example profiles load.
- First run: failed before the installer existed (no module `testlab`).

### T-261 The scenarios of the installer
- Class: `test_testlab.ScenarioTest`.
- Expected: `list` shows `api-load`, `failures`, `loopback`, `network-fault`, `rhel-cis` and `soak`. `loopback` and `network-fault` use the variables `dev/netfault/omb-vm-vars.yml` of the release and need 0.3.8 or later. Only `network-fault` installs the fault helper. Its default mode `check` takes 20 minutes, `full` takes 12 hours, and `check-basic` has no delay, loss or rate. An unknown scenario gives the list of the scenarios.
- First run: failed before the scenario files existed.

### T-262 The default version is the newest release
- Class: `test_testlab.VersionTest`.
- Expected: without `--version`, the installer uses the newest release tag by semantic version (0.3.10 is newer than 0.3.9). Tags such as `0.3.10-rc1` and `latest` are not releases. A version without a tag, a version older than the scenario needs and a text that is not a version are refused.
- First run: failed before the installer existed.

### T-263 A change of version, scenario or profile gives a reinstall
- Class: `test_testlab.InstallPlanTest`.
- Expected: the same version, scenario and profile keep the installation. No state file, another version, another scenario, another profile or `--reinstall` give a reinstall. The message tells the reason, for example `version 0.3.8 -> 0.3.9`.
- First run: failed before the installer existed.

### T-264 Install, cleanup and uninstall run their steps in sequence
- Classes: `test_testlab.InstallTest`, `test_testlab.CleanupAndUninstallTest`.
- Expected: a reinstall has these steps: look for a load test, read the state and remove the old installation. Then start the brokers, empty them, install the new version and send one file through each pair. A matching installation is only started and checked. The playbook gets the variables file of the release tag and the address of the broker host. The profile variables win over the scenario. The `sudo` password goes into a file that the installer removes after the command. A container bridge uses the Docker connection of Ansible and no password. A failed check fails the command. A broker VM gets the files of the checkout before the first command. `cleanup` stops the bridge, empties the brokers, creates the shares again, deletes the database and starts the bridge. `uninstall` removes the bridge and the brokers, or with `--bridge-only` only the bridge.
- First run: failed before the installer existed.

### T-265 No change while a load test runs
- Class: `test_testlab.RunLockTest`.
- Expected: while the broker host shows a load test, `install`, `cleanup`, `uninstall` and `run` stop before they change something. They also do not copy files to a broker VM. The message shows the process and tells about `--force`. With `--force`, the installer does not look for a load test. `status` shows the installation and the load test. The check finds a real process with the name `python3 dev/loadtest/loadtest.py`, but not its own `ps` and `grep`.
- First run: failed before the installer existed.

### T-266 run starts the test of the installed scenario
- Class: `test_testlab.RunTest`.
- Expected: `run` refuses a scenario that is not installed. `run loopback` does the check of T-264. `run network-fault` makes the timetable with the values of the mode and starts the load test with `--vm <bridge>` and the bridge address. On a broker VM, the run goes into the background and uses `ssh-from-brokers`. A container bridge uses `--fault-cmd 'docker exec <container>'`. An unknown mode gives the list of the modes.
- First run: failed before the installer existed.

### T-267 The broker host script makes the correct commands
- Class: `test_brokers.BrokerScriptTest`.
- Expected: in a dry run, `up` starts the compose stack with the load test override and runs `dev/loopback-setup.sh`. `clean` deletes all files in the shares, also in `.done`. It clears the IBM MQ queues but not the alias queue. It purges the RabbitMQ queues and creates the Service Bus emulator again. `verify` deletes only the check files. `down` deletes the files and the volumes. `run` makes the timetable with `dev/loadtest/faultplan.py` and starts the load test, in the background with a log file when asked. The last line of the script calls `main` and exits on the same line.
- First run: the tests were written together with the script. In the live check T-269, the script was changed while it ran the load test. After the run, bash read the changed file and stopped with a syntax error. Now all commands are in the function `main`.

### T-268 The bridge playbook removes the old installation in the correct sequence
- Class: `test_bridge_playbook.BridgePlaybookTest`.
- Expected: the removal stops `omb.service`, the database, the backup timer, `omb-network.service` and `omb-postgres-volume.service` before it removes the network and the volume. It removes the faults before the helper. It removes the Quadlet units, `/etc/omb`, the helper, its `sudo` rule and the state file. It keeps the image for a reinstall of the same version. The database reset also stops `omb-postgres-volume.service`. The state file has version, scenario, profile, time and commit, and all users can read it. The `sudo` rule is checked with `visudo`. ansible-lint passes with the production profile.
- First run: ansible-lint found a task that ran on `changed` (no-handler). The restart of chrony is now a handler.

### T-269 Live check: install, version change, cleanup, run and uninstall with local brokers
- Manual: the bridge host is the Rocky Linux 9 container `omb-vm` (`dev/netfault/container-vm.sh --start-only 0.3.8 0.3.9`). The brokers run in Docker on the same computer. The profile is `container` with the local image of PostgreSQL.
- Steps and expected results:
  1. `install loopback --version 0.3.8` on an empty host: the removal finds nothing, the installation and the check pass.
  2. The problems of the manual reinstall of 0.3.9 on the Mac are made again. `podman network rm -f omb` removes the network, but systemd keeps `omb-network.service` active. A restart of Samba removes the shares. `.done` has an old file, and `rabbit_dlq_DPCU2` has a message. Then `install network-fault --version 0.3.9` tells `version 0.3.8 -> 0.3.9, scenario loopback -> network-fault`. The check passes. The database has only the keys of the new check. The image of 0.3.8 is removed. The shares and the queues are empty.
  3. `cleanup` with a new message in `rabbit_dlq_DPCU2`: empty queue, empty shares, new database, the check passes.
  4. `run network-fault check-basic` (20 minutes, reject, flap and cut): the report shows no loss, no duplicates and no wrong order. During the run, `status` shows the load test and `cleanup` stops with `a load test runs on the broker host`.
  5. `uninstall`: no Quadlet unit, no `/etc/omb`, no fault helper, no state file, no Podman network `omb`, no volume, no secret, no image of the bridge. The broker containers are removed.
- Result (2026-12-21): passed. Step 1 took 2 min 43 s, step 2 took 3 min, step 3 took 1 min 24 s. Step 4: 2,752 messages (DPCU1 929, DPCU2 930, DPCU3 893), 0 lost, 0 duplicates, 0 out of order, 0 dead letters. The slowest recovery was 118 s after the cut of the IBM MQ link. The kernel of the cloud host has no tc netem, thus the check used the mode `check-basic`.

### T-270 Live check: a broker host over SSH
- Manual: the same bridge container. The broker host is the same computer, but the installer reaches it over SSH (port 2222) and uses the folder `omb-testlab-remote`. The profile has `brokers.ssh`.
- Expected: before the first command, the installer copies the files of the checkout to the folder. `install network-fault` passes. `upgrade` keeps the installation (`keep: version 0.3.9 and scenario network-fault are installed`) and the check passes. `run network-fault check-basic` starts the load test in the background and returns. `status` shows the run, and `install loopback` stops with `a load test runs on the broker host`. The report on the broker host shows no loss, no duplicates and no wrong order.
- Result (2026-12-21): passed. The installation took 2 min 46 s. `run` returned immediately, and the load test continued on the broker host. The report: 2,752 messages (DPCU1 929, DPCU2 930, DPCU3 893), 0 lost, 0 duplicates, 0 out of order, 0 dead letters.

### T-271 The load test kills the database in the VM
- Class: `dev/loadtest/tests/test_network_faults.FaultStepTest`, test `test_database_in_the_vm_is_killed_with_systemctl`.
- Expected: the plan target `omb-postgres` sends `systemctl kill --signal=SIGKILL omb-postgres.service` to the bridge host. After the down time, it sends `systemctl start omb-postgres.service` and waits until the bridge is ready. The report has the step. The plan refuses `pause` and `restart` for `omb-postgres`.
- First run: failed before the target existed.

### T-272 The failure plan for a bridge in a VM
- Class: `test_testlab.FailurePlanTest`.
- Expected: `dev/testlab/plans/failures-vm.txt` is a valid plan. It kills `omb-postgres` and not the `postgres` container of the broker host. It has steps for RabbitMQ, IBM MQ, the Service Bus emulator, Samba and the bridge. All steps end before 47 minutes.
- First run: failed before the plan existed.

### T-273 The scenario rhel-cis copies the release and starts the VM test
- Class: `test_testlab.RhelCisTest`.
- Expected: `install rhel-cis` removes the old installation and copies the archive of the release tag to `/var/lib/omb-testlab/release`. It does not start the brokers. `run rhel-cis` starts `e2e/rhel-vm-test.sh` with `ssh -t <bridge> sudo`, or with `docker exec` for a container. Then it copies `e2e-cis.log` and `cis-results` to `rhel-cis-<version>`. `cleanup` refuses this scenario. The bridge playbook has the action `rhel-prepare`, and the removal also removes the leftovers of the VM test (RabbitMQ, registry, `50-e2e.conf`).
- First run: failed before the scenario existed.

### T-274 The loopback setup waits for the Samba configuration
- Class: `LoopbackSetupTest`.
- Expected: the dry run shows `wait for /etc/samba.conf in the samba container` before the first share `[smb_to_DPCU1]`.
- First run: in a live check, `brokers.sh up` failed with `awk: /etc/samba.conf: No such file`. The Samba container had started, but it had not yet written its configuration. The test failed before the wait existed.

### T-275 The scenario api-load uses Keycloak on the broker host
- Class: `test_testlab.ApiLoadTest`, and `test_brokers.BrokerScriptTest` for `up --keycloak` and `run --api`.
- Expected: `install api-load` starts the brokers with `up --keycloak`. The installer adds the configuration of the scenario to `omb_config` of the release. This is the database mode with the seed file and the users `ada`, `otto` and `vera`. It also has the issuer `http://<broker address>:8180/realms/omb` with the audience `omb-api`. The six routes and their passwords stay. Other scenarios keep the configuration of the release. `run api-load` starts the traffic, waits for its start, then starts `apiload.py` with the bridge address and the Keycloak address of the broker host. The run waits for both and fails when one fails.
- First run: failed before the scenario existed.

### T-276 Live check: the scenarios failures, soak, api-load and rhel-cis
- Manual: the bridge host is the Rocky Linux 9 container `omb-vm`, as in T-269. The brokers run in Docker on the same computer. The profile is `container` with the local image of PostgreSQL. The release is 0.3.9.
- Steps and expected results:
  1. `install failures`, then `run failures` (47 minutes): each step ends, and the bridge is ready again after it. No message is lost or duplicated.
  2. `install soak` tells `scenario failures -> soak` and installs again. `run soak check` (10 minutes): no loss, no duplicates and no wrong order.
  3. `install api-load` starts Keycloak. The bridge has the issuer of the broker host and reads its routes from the database. `run api-load` (20 minutes): no request fails, and no message is lost or duplicated.
  4. `install rhel-cis` removes the bridge and copies the release to `/var/lib/omb-testlab/release`.
- Result (2026-12-21): passed, with one known order error.
  1. The first try stopped with `cannot run omb-netfault on the bridge host`, because the scenario has no fault helper (T-277). After the correction: 5,847 messages (DPCU1 1,966, DPCU2 1,965, DPCU3 1,916), 0 lost, 0 duplicates, 0 dead letters. The database in the VM restarted after each kill, and the bridge was ready after 60 s and 30 s. DPCU3 message 373 arrived 34 s late. The test sent it 4 s before `kill -9` of the bridge. The lock of Service Bus held it back for 60 s. The queues of the loopback setup have no sessions. This is the documented limit of Service Bus without sessions (`docs/configuration-reference.md`, "Strict order needs sessions").
  2. 694 messages, 0 lost, 0 duplicates, 0 out of order.
  3. 2,245 messages, 0 lost, 0 duplicates, 0 out of order. 27,365 requests, 0 errors, 13,238 of them with a bearer token of Keycloak. 14 configuration changes. The routes of the scenario retry forever, thus the outage of IBM MQ gave no dead letters, and the resend found none.
  4. The installation passed. The VM test itself needs a VM with SELinux and was not done in the cloud.

### T-277 The load test needs the fault helper only for network faults
- Classes: `dev/loadtest/tests/test_network_faults.BridgeHostCheckTest`, and `FaultStepTest` for the cleanup.
- Expected: before the run, a plan with network faults clears the faults with the helper. A plan without network faults only runs `true` on the bridge host. A failed connection stops the run with `cannot connect to the bridge host`. A wrong clock stops the run. At the end, the cleanup calls the helper only for a plan with network faults.
- First run: in the live check of the scenario `failures`, the load test stopped with `cannot run omb-netfault on the bridge host`. This scenario has no helper. It only needs `systemctl` for the database in the VM. The tests failed before the change.

## Order with bursts and restarts

### T-278 An older file that waits stops the newer files
- Classes: `bridge.StableForReadLockTest` (tests `anOlderFileThatChangedStopsTheNewerFilesOfThePoll`, `aNewOlderFileStopsTheNewerFilesOfThePoll`, `theStopEndsWithThePollEvenWhenTheWaitingFileIsGone`), `bridge.SmbSourceUriTest` (test `usesTheReadLockOfTheBridgeAndNoFileAge`), `bridge.SmbStableForIT` (test `newerFilesWaitForAnOlderFileThatChanges`).
- Expected: in a poll, the first file that waits stops all newer files of that poll. The stop ends at the next poll, also when the waiting file is gone. The endpoint has `pollStrategy=#ombStableForPoll-<route>`. With real Samba, an older file that changes its size for 4 s arrives before two newer files.
- First run: `SmbStableForIT` failed with 0.3.9: the two newer files arrived first. In the third 12-hour network fault test, three burst files arrived 3 to 9 s late: DPCU1 seq 3777, DPCU2 seq 6243 and 6257.

### T-279 The read lock logs a changed file and a file that appears late
- Class: `bridge.StableForReadLockTest` (test `aFileThatAppearsAfterNewerFilesWereReadGivesAWarning`).
- Expected: a file that changes while it waits gives one `INFO` line with the old and new size and time. A file that appears after a newer file was read and moved gives a `WARN` line with both names.
- First run: failed before the correction.

### T-280 The Service Bus pair of the loopback uses sessions
- Class: `dev.LoopbackSetupTest` (test `theServiceBusPairUsesSessions`).
- Expected: the routes of DPCU3 in `config/loopback-test.yml`, `dev/loadtest/routes-retry-forever.yml` and `dev/netfault/omb-vm-vars.yml` have `sessions: true`. The emulator subscription `asb_from_DPCU3` requires sessions.
- First run: failed before the correction. In the third 12-hour network fault test, DPCU3 seq 3635 arrived 60 s late after the planned restart of the bridge. Service Bus gave it again only when its lock expired.

### T-281 Live check: order with bursts and restarts
- Manual: a 14-minute load test with the bridge in the Rocky 9 container `omb-vm`, with DPCU3 on sessions. It had 4 bursts of 300 messages for each pair and 3 restarts of the bridge.
- Expected: no lost, duplicate or out-of-order messages.
- Result (2026-12-22): passed. 5,320 messages, 0 lost, 0 duplicates, 0 out of order. After a restart, the bridge gave back one DPCU3 message that arrived during the stop.

### T-319 A known older file that a listing skips stops the newer files
- Classes: `bridge.StableForReadLockTest` (tests `aKnownOlderFileThatOneListingSkipsStillStopsTheNewerFiles`, `theShareIsAskedOnlyForAKnownOlderFileThatTheListingSkips`, `theStopEndsWithThePollEvenWhenTheWaitingFileIsGone`), `bridge.SmbStableForIT` (test `theReadLockFindsAKnownFileOnTheShareByThePathOfTheListing`).
- Expected: a listing skips an older file that the read lock knows and did not read. Then the read lock asks the share for the file. If the file is there, the newer files wait. If it is not there, the read lock forgets it and the newer files go. The read lock does not ask the share when no listing skips a file. With real Samba, the path of the listing finds the file on the share.
- First run: failed before the correction. In the fourth 12-hour network fault test, DPCU1 seq 3751 arrived after seq 3761. It waited in one poll, and the next listing skipped it. The file times on the share were in the correct order.

### T-320 A newer file that failed gives no warning
- Class: `bridge.StableForReadLockTest` (test `aNewerFileThatFailedGivesNoWarningForAnOlderFile`).
- Expected: when the bridge puts a newer file back after an error, an older file that appears later gives no `WARN` line.
- First run: failed before the correction. In the fourth 12-hour network fault test, DPCU2 seq 1681 gave the warning, but it arrived before seq 1682. Seq 1682 failed during a link flap.

### T-321 Live check: order with bursts and restarts after the listing correction
- Manual: a 12-minute load test with the bridge in the Rocky 9 container `omb-vm`. It had 4 bursts of 300 messages for each pair and 3 restarts of the bridge.
- Expected: no lost, duplicate or out-of-order messages, and no dead letters.
- Result (2026-12-23): passed. 4,429 messages, 0 lost, 0 duplicates, 0 out of order, 0 dead letters.

## Installer omb-install

The unit tests use a fake bridge host. Run them with
`python3 -m unittest discover -s deploy/installer/tests`.

### T-282 The answer file and the command line
- Classes: `deploy/installer/tests/test_omb_install.AnswersTest` and `CommandLineTest`.
- Expected: the example file is correct and has all keys. A wrong section, key or value gives an error with the cause. Missing answers are in one list. The saved answers have no password files.

### T-283 The passwords and the password hash
- Classes: `test_omb_install.PasswordTest` and `ui.InstallerPasswordHashTest`.
- Expected: passwords come from files or from `OMB_INSTALL_...` variables. All special characters stay. The installer refuses an empty password, a line break and `${`. The password encoder of the bridge accepts the hash that the Python code makes.

### T-284 The checks of the host
- Class: `test_omb_install.CheckTest`.
- Expected: RHEL, Rocky Linux and AlmaLinux pass with version 9.5 or later and with version 10. A wrong system, version, processor type or Podman version stops the installation before the first change. The same is true for a disk that is too small and for a port that is not free. A message system without connection gives a warning. A database without connection gives an error. An installation of the Ansible role is not changed.

### T-285 The variables of the role
- Class: `test_omb_install.InstallTest`.
- Expected: the role gets the image with the digest of the release, the environment, the ports and the configuration. No password is in the command line, the variables file, the saved files or the output. The files of the installer have mode 0600.
- First run: the test of the registry mirror failed. The image name contained the tag and a part of the digest. The code is corrected.

### T-286 A second run
- Class: `test_omb_install.SecondRunTest`.
- Expected: the current passwords and the database password stay. The same administrator password keeps its hash, thus the bridge does not restart. The type of the database does not change. A failed run can be repeated. An installed version is not replaced by a different version. A new port closes the old port in firewalld. The password of a removed connection goes away.

### T-287 The questions
- Class: `test_omb_install.QuestionsTest`.
- Expected: a wrong answer gives the question again. The current answers are the defaults. "No" at the end changes nothing.

### T-288 The offline archive
- Class: `test_omb_install.OfflineTest`.
- Expected: the images come from the archive, and the installer downloads nothing. A damaged image or a wrong processor type stops the installation.

### T-289 The status
- Class: `test_omb_install.StatusTest`.
- Expected: the status is good only when the services are active and the bridge is healthy and ready.

### T-290 The run over SSH
- Class: `test_omb_install.RemoteTest`.
- Expected: the installer copies itself, runs with `sudo` and always deletes the copy. Passwords go only through the input of `ssh`. `check` and `status` do not copy the images.

### T-291 The release workflow builds and signs the archives
- Class: `build.InstallerReleaseTest`.
- Expected: the workflow builds the archives after it pushed the image, with the digest of that image. It signs them, and `SHA256SUMS` contains all files.

### T-292 The archives
- Class: `deploy/installer/tests/test_build_installer.BuildInstallerTest`.
- Expected: the archives have the installer, the role and the two collections with their licenses. The offline archives also have the images of one processor type. The same input gives the same bytes.

### T-293 to T-297 Live check: the installer on new hosts
- Script: `e2e/installer-e2e.sh`. The hosts are systemd containers of `e2e/installer/Dockerfile` without Podman and Ansible. The bridge image is the image of this branch from a local registry. The passwords have quotation marks, braces, `$`, `%` and a backslash.

| Test | Expected |
|---|---|
| T-293 | `check` changes nothing. `install` installs the packages, the images and the bridge. The administrator can log in, and a message goes through a new route. No password is in a file of the host |
| T-294 | A second run changes the port. The route and the database password stay. The old port is closed. A run without a change does not restart the bridge, also when the answer file gives the same passwords again |
| T-295 | A run that fails shows the cause. The same command then installs the bridge |
| T-296 | The offline archive installs the bridge in a network without internet access. The bridge also restarts there |
| T-297 | `check`, `install`, a run with questions and `status` over SSH. `sudo` asks for a password and uses its own terminal (`use_pty`). Then a run without a terminal and without a `sudo` password. No copy stays on the host |

- Result (2026-12-22): T-293 to T-297 passed on Rocky Linux 9.9 and on AlmaLinux 9.9 (Podman 5.8, ansible-core 2.14.18, x86_64). SELinux is not enforcing in a container. The run on a VM with SELinux is open.

### T-298 The guides have the current version
- Class: `dev.DocsVersionTest`.
- Expected: the commands of the installation guide and the Ansible README have the version of `pom.xml`.
- First run: failed. The section for RHEL 9 and the Ansible README had 0.2.1.

### T-299 The update
- Classes: `test_omb_install.UpdateTest`, `UpdateExternalTest`, `PipeTest` and `FailureTest`.
- Expected: the order is images, stop, dump, new version. The settings and passwords stay. Only root can read the dump.
- Expected after a failure, after Ctrl-C and after a failed dump: the files of the old version are back, and the old version runs. The installer does not restore the dump. An update that did not end keeps the files of the old version for the next run.
- Expected refusals: a different major version of PostgreSQL, a missing image of the old version, and an older version without `--allow-older`. The same version changes nothing.
- First run: failed before the command existed.

### T-300 The removal
- Class: `test_omb_install.UninstallTest`.
- Expected: `uninstall` removes the units, containers, images, passwords and ports of the bridge, and nothing of other programs. The database, its password and the configuration stay, and a new installation uses them. `--delete-data` needs a terminal and the word `delete`. A command that failed can be repeated. An external database stays.
- First run: failed before the command existed.

### T-301 Update and removal over SSH
- Class: `test_omb_install.RemoteTest`, method `test_update_and_uninstall`.
- Expected: the options go to the host. `update` copies the images, `uninstall` does not.

### T-302 The role restarts only what changed
- Class: `deploy/ansible/tests/test_omb_rhel.QuadletUnitTest`.
- Expected: a changed unit of the database restarts the database. A bridge that the role started in the same run does not start again.

### T-303 to T-306 Live check: update and removal
- Script: `e2e/installer-e2e.sh` with `MODE=update` (T-303 to T-305) and `MODE=ssh` (T-306). The script makes two later versions from the image of this branch. Version 99.1.0 adds a table. Version 99.2.0 adds the same table and then fails in a second migration. Both have PostgreSQL 18.6 in the place of 18.7.

| Test | Expected |
|---|---|
| T-303 | The update to 99.2.0 fails and shows the SQL error. The old version runs again with the old images and the changed database. A message goes through the route |
| T-304 | An update that gets the signal of a closed SSH connection goes back. The next update installs 99.1.0 and the other PostgreSQL image. The route and the passwords stay. `update --allow-older` then returns to the first version |
| T-305 | `uninstall` leaves only the data and the database password. A new installation uses the data, and the route operates again |
| T-306 | `uninstall --delete-data` over SSH asks two times. No file, password, volume, container or image stays |

- Result (2026-12-22): T-293 to T-297 and T-303 to T-306 passed on Rocky Linux 9.9 and on AlmaLinux 9.9 (x86_64 containers, SELinux not enforcing). T-180 to T-186 and T-200 of the changed role passed on Rocky Linux 9.9.
- First run of T-305: failed. After an update, `uninstall` left the PostgreSQL image of the version before. The code is corrected.

### T-307 The installation on Kubernetes
- Classes: `test_omb_install_kubernetes.KubernetesInstallTest` and `KubernetesCommandLineTest`. A fake cluster answers the `helm` and `kubectl` commands.
- Expected: `check` changes nothing, and a problem stops the installer before the first change. The chart gets the answers. No password is in a command, in the Helm values or in the ConfigMap. A second run keeps the passwords. The installer refuses a release of a different tool.
- First run: failed before the module existed.

### T-308 A failed installation on Kubernetes
- Class: `test_omb_install_kubernetes.KubernetesFailureTest`.
- Expected: a wrong change of the settings goes back to the last good Helm revision and its Secret. The next run continues after a run that was killed.
- First run: failed before the module existed.

### T-309 The update on Kubernetes
- Class: `test_omb_install_kubernetes.KubernetesUpdateTest`.
- Expected: the dump of a CloudNativePG database comes before the new version. A dump that fails changes nothing. A failure and Ctrl-C go back to the old version. An older version needs `--allow-older`.
- First run: failed before the module existed.

### T-310 The removal on Kubernetes
- Class: `test_omb_install_kubernetes.KubernetesUninstallTest`.
- Expected: `uninstall` keeps the database cluster and the answers. `--delete-data` deletes them after a second confirmation.
- First run: failed before the module existed.

### T-311 to T-314 Live check: the installer on Kubernetes
- Script: `e2e/installer-kubernetes-e2e.sh`. It uses a kind cluster with RabbitMQ, PostgreSQL and the CloudNativePG operator. Version 99.1.0 adds a table. A migration of version 99.2.0 fails.

| Test | Expected |
|---|---|
| T-311 | `check` changes nothing. `install` uses an external database, and a message goes through a new route. No password is in the Helm values or in a ConfigMap. A second run with the same answer file does not restart the bridge |
| T-312 | The update to 99.2.0 fails and shows the SQL error. The old version runs again. The update to 99.1.0 then works, and the route stays |
| T-313 | The installer makes a CloudNativePG database. `update` writes a dump that only the user can read. After `uninstall` and a new installation, the route operates again |
| T-314 | `uninstall --delete-data` needs a terminal. Only the empty namespace stays |

- Result (2026-12-22): T-311 to T-314 passed with Helm 3.22 and with Helm 4.3 (kind, Kubernetes 1.36.1, CloudNativePG 1.31.0, x86_64).
- First run of T-311: failed. The answer file gave the administrator password again, and the new hash restarted the bridge. The installer now keeps the hash of the same password. The correction is also for Linux (T-286, T-294).

### T-315 A start after failed starts
- Class: `deploy/ansible/tests/test_omb_rhel.QuadletUnitTest`, method `test_a_start_after_failed_starts_is_not_refused`.
- Expected: the role resets the failed state of the services before it starts them.
- First run: failed. T-295 found the problem on Rocky Linux 10. A repeated run came less than ten seconds after the failed run, and systemd refused the start.

### T-316 Live check: version 10
- Scripts: `e2e/installer-e2e.sh` with the images for Rocky Linux 10 and AlmaLinux 10, and `e2e/rhel-quadlet-e2e.sh` with Rocky Linux 10.
- Expected: T-293 to T-297 and T-303 to T-306 pass for the installer. T-180 to T-186 and T-200 pass for the role.
- The test machine has cgroups v1, but Podman 6 needs cgroups v2. `e2e/rhel/cgroup2-init.sh` gives the test host its own cgroups v2 tree. The tree has no controllers, thus the test host has no limit for the number of processes.
- Result (2026-12-22): the installer tests passed on Rocky Linux 10.3 and AlmaLinux 10.3. The role tests passed on Rocky Linux 10.3. The hosts had Podman 6.1.4 and ansible-core 2.16.19 (x86_64). All these tests also passed again on Rocky Linux 9.9. RHEL 10 itself, SELinux in enforcing mode and arm64 are open.

### T-317 Ubuntu 26.04
- Classes: `deploy/installer/tests/test_omb_install.UbuntuTest`, and `deploy/ansible/tests/test_omb_rhel.QuadletUnitTest`, methods `test_ufw_rules_come_before_the_first_start`, `test_ufw_task_with_and_without_ufw` and `test_ubuntu_packages`.
- Expected: `check` accepts Ubuntu 26.04 and refuses other Ubuntu versions. It finds missing packages, a missing package source and a host without AppArmor. The plan shows the rules for an active `ufw`, and the installer deletes only its own rules. The role adds the rules before the first start.
- First run: failed. The installer and the role did not know Ubuntu. The role test on Rocky Linux 10.3 then found a second problem. Ansible 2.19 and later evaluates a loop before its condition, thus the role failed on hosts without `ufw`.

### T-318 Live check: Ubuntu 26.04 with an active ufw
- Scripts: `e2e/installer-e2e.sh` with the image of `e2e/installer/Dockerfile.ubuntu`, and `e2e/rhel-quadlet-e2e.sh` with an image that contains Podman (refer to the header of `e2e/rhel/Dockerfile`).
- Expected: T-293 to T-297 and T-303 to T-306 pass for the installer. T-180 to T-186 pass for the role. Other computers can connect to the web UI through `ufw`. After the removal, `ufw` has no rule of the bridge.
- Result (2026-12-22): all these tests passed on Ubuntu 26.04.1 with Podman 5.7.0 and ansible-core 2.20.1 (x86_64). On Rocky Linux 9.9, T-293 to T-295, T-297 and T-306 passed again. On Rocky Linux 10.3, T-293 to T-295, T-303 to T-305 and the role tests passed again.
- The test host is a container, thus AppArmor was off. A VM with AppArmor and arm64 are open.

### T-319 A bridge host without tar
- Classes: `deploy/installer/tests/test_omb_install.RemoteTest`, methods `test_the_host_needs_no_tar` and `test_a_copy_that_fails_leaves_no_folder`, and `deploy/installer/tests/test_build_installer.BuildInstallerTest`, method `test_the_download_works_with_python_3_9`.
- Expected: the copy over SSH needs only `python3`, `mktemp` and `rm` on the host. A copy that fails leaves no folder in `/var/tmp`. The build of the archives accepts Python 3.9.
- First run: failed. The first test in a VM found both problems. A minimal installation of Rocky Linux 9 has no `tar`, and the Python of macOS is 3.9.
- Live check: the image of `e2e/installer/Dockerfile` has no `tar` now. T-296, T-297 and T-306 passed on Rocky Linux 9.9. T-297 and T-303 to T-306 passed on Rocky Linux 10.3 (2026-12-23).

### T-320 Live check: the installer in a VM with SELinux
- Procedure: a manual test in a UTM VM on a Mac with Apple silicon. The VM has Rocky Linux 9.9 (aarch64), the CIS Level 2 profile and SELinux in enforcing mode. The installer ran on the Mac with `--host` and the offline archive for arm64.
- Expected: the installation is successful. The two containers run as `container_t`. The database volume and `/etc/omb` have the label `container_file_t`. SELinux denies nothing. All this is also true after a restart of the VM.
- Result (2026-12-23, version 0.4.0): passed, after the installation of `tar` by hand (refer to T-319). The login to the web UI was successful.
- Result (2026-12-23, version 0.4.1): the update from 0.4.0 to 0.4.1 and the removal with `--delete-data` passed on the same VM without `tar`. SELinux denied nothing.

### T-321 Clear names and questions
- Classes: `deploy/installer/tests/test_omb_install.UpdateTest`, method `test_the_download_comes_before_the_stop_and_the_dump_after_it`, `test_omb_install.UninstallTest`, methods `test_the_word_to_type_is_clear` and `test_the_word_to_type_is_bold_and_red_only_in_a_terminal`, and `test_omb_install_kubernetes.KubernetesUpdateTest`, method `test_a_dump_and_the_new_version`.
- Expected: the name of the dump has the old and the new version. It starts with `before-update-`, because the daily cleanup deletes files with the name `omb-*.dump`. The word to type is in quotes, and in a terminal it is bold and red.
- First run: failed. The dump had only the old version in its name, and the word was part of the sentence.

### T-322 The branding folder
- Classes: `deploy/installer/tests/test_omb_install.BrandingFilesTest`, and `test_build_installer.BuildInstallerTest`, method `test_the_branding_example_is_ready_for_the_installer`.
- Expected: the installer finds the files that `branding.yml` names, and reads only these files. It refuses a missing file, a path to a different folder, a file above the limit of the bridge, and settings outside `omb.branding`. The error shows the line or the file. The example in the archive is correct.
- First run: failed. The installer did not know the section `[branding]`.

### T-323 The branding on Linux
- Classes: `deploy/installer/tests/test_omb_install.BrandingTest`, and `RemoteTest`, method `test_the_branding_goes_to_the_host`.
- Expected: the role gets the files. The questions keep, change or remove the branding. An answer file without a folder removes it, and the plan shows this. An update keeps the branding, also after a failure. Over SSH, the files go to the host together with the installer. The saved answers do not have the new section, thus version 0.4 can read them.

### T-324 The branding on Kubernetes
- Class: `deploy/installer/tests/test_omb_install_kubernetes.KubernetesBrandingTest`.
- Expected: `branding.yml` is in the ConfigMap `<release>-branding`, and each other file is in its own ConfigMap, also binary files. A changed file starts a new pod. After a failure, the old files come back. `uninstall` keeps the files, and `--delete-data` deletes them.

### T-325 The branding in the role and the chart
- Classes: `deploy/ansible/tests/test_omb_rhel.QuadletUnitTest`, method `test_branding_files`, and `deploy/helm/omb/tests/test_chart.py`, method `test_branding_settings_become_omb_branding_and_files_come_from_a_configmap`.
- Expected: the bridge reads `branding.yml` from the folder with the files. Without branding, the unit does not change. In the chart, `branding.settings` has priority.

### T-326 Live check: the branding on a new server
- Script: `MODE=branding e2e/installer-e2e.sh`. T-297, T-303 and T-304 also use the branding now.
- Expected: the login page has the title and the logo of the example. A run without a change does not restart the bridge. A missing logo stops the run before the first change. A wrong color gives an error with the name of the setting. A run without the folder brings the default look back.
- Result: passed on Rocky Linux 9.9 (x86_64, 2026-12-23). The test host is a container without SELinux.
- Result with SELinux enforcing (2026-12-24, version 0.5.1): a manual test passed in a Rocky Linux 9.9 VM (aarch64, CIS Level 2). It installed the branding, changed the logo of the running bridge and removed the bridge. SELinux denied nothing.

### T-327 Live check: the branding on Kubernetes
- Script: `e2e/installer-kubernetes-e2e.sh`.
- Expected: the login page has the title and the logo of the example. After a wrong color, the old branding runs again. An update keeps the branding.
- Result: passed in a kind cluster (x86_64, 2026-12-23).

### T-328 One ConfigMap for each branding file
- Class: `deploy/installer/tests/test_omb_install_kubernetes.KubernetesBrandingTest`.
- Expected: two fonts of 1 MiB each are permitted. One file with more than 1 MiB is refused before the first change. The ConfigMap of a removed file goes away. An update moves the files of version 0.5.0 out of their one ConfigMap. After a failed update, this one ConfigMap comes back.

### T-329 Branding files from more than one ConfigMap in the chart
- Class: `deploy/helm/omb/tests/test_chart.py`, method `test_branding_files_come_from_more_than_one_configmap`.
- Expected: the pod mounts all ConfigMaps of `branding.existingConfigMaps` together at `/branding`, with and without `branding.existingConfigMap`.

### T-330 Live check: two fonts of 1 MiB each on Kubernetes
- Script: `e2e/installer-kubernetes-e2e.sh`.
- Expected: the web UI gives both fonts without a change. An installation without the fonts deletes their ConfigMaps.
- Result: passed in a kind cluster (x86_64, 2026-12-23). In the same cluster, a manual test updated the published version 0.5.0. The files moved into the new ConfigMaps. After a failed update, the one ConfigMap of 0.5.0 came back.

### T-331 The examples for the custom style sheet
- Class: `BrandingTest`, method `customCssExamplesMatchTheOriginalStyleSheet`.
- Expected: `dev/branding-example/custom.css` uses only classes and variables of the original style sheet. Each example that is not active is one comment with its own last line.
- Browser check: all examples together changed the login page and the overview as described, in light and dark mode (Chromium, 2026-12-23).

### T-332 The services of version 8 in the role
- Class: `deploy/ansible/tests/test_omb_rhel.QuadletUnitTest`, methods with the comment `T-332`.
- Expected: on version 8, the role writes normal services with the same settings as the Quadlet units. Special characters in the values stay unchanged. A service is started only when its container is healthy, and the wait ends when the container stops. The host starts the services. A shutdown of the host stops the bridge before its database.

### T-333 Version 8 in the installer
- Class: `deploy/installer/tests/test_omb_install.Version8Test`.
- Expected: `check` accepts RHEL, Rocky Linux and AlmaLinux 8.10 with Podman 4.9. It refuses 8.9 and an older Podman. The installer installs `podman-plugins`. Ansible uses the Python of the system. A failed update brings the old services back, and `uninstall` removes them.

### T-334 The start of the installer
- Class: `deploy/installer/tests/test_omb_install.StartTest`.
- Expected: the code has only the syntax of Python 3.6. The start file finds Python, also through a symbolic link, and tells when Python is missing. An error of the Kubernetes part has no stack trace.

### T-335 Live check: version 8
- Script: `HOST_IMAGE=omb-e2e/installer-rocky8 e2e/installer-e2e.sh`. Build the image from `e2e/installer/Dockerfile` with `BASE=rockylinux/rockylinux:8` or `BASE=almalinux:8`.
- Expected: T-293 to T-297, T-303 to T-306 and T-326 pass. A stop of the service gives no error, and no container is in a scope of systemd.
- Manual checks of the role: Ansible installs Podman, and a second run changes nothing. An image that does not start is rolled back by `podman auto-update`. At a shutdown of the host, the bridge stops first and then the database. After the start of the host, both run again.
- Result (2026-12-28): T-293 to T-296, T-303 to T-305, T-326 and the manual checks passed on Rocky Linux 8.10. T-297 and T-303 to T-306 passed on AlmaLinux 8.10 (Podman 4.9.4, ansible-core 2.16.3, runc, x86_64). On Rocky Linux 9.9, T-297, T-303 to T-306 and T-326 passed again. SELinux was not enforcing in these containers.
- Result (2026-12-29): the product owner did the test in a RHEL 8 VM in VMware, and it passed. The test used the offline archive, SELinux in enforcing mode and customer branding. The checks after the installation and after a restart of the VM passed. The removal was not part of this test.

### T-336 More users in the answer file
- Class: `deploy/installer/tests/test_omb_install.UsersTest`, the methods for sections, passwords, variables and questions.
- Expected: a section `[user <name>]` gives a role and a password file. The installer refuses a wrong role, a wrong name and an unknown key. It also refuses two sections with the same name, and two names that are different only in capital letters. A name that is too long for the Secret of Kubernetes is also refused. Two different names never have the same variable. A variable of version 0.6 whose name looks like that of a user stays, also in an update. Only the same name as that of a real user is refused. The installer never uses the password of a removed connection as the hash of a user. The questions keep, change and remove users. They find a user also with other capital letters. The saved answers contain no names of password files.

### T-337 More users on Linux
- Class: `deploy/installer/tests/test_omb_install.UsersTest`, the methods with a run of the installer.
- Expected: the role gets the names, the roles and only the hashes of the passwords. A new user without a password stops the run before the first change. The next run and an update keep the users and their hashes. A user without a section is removed with the Podman secret, and the plan shows the name. After a failed run, the next run or `uninstall` removes this secret. `uninstall` removes all hashes.

### T-338 More users on Kubernetes
- Class: `deploy/installer/tests/test_omb_install_kubernetes.KubernetesInstallTest`, method `test_more_users_of_the_web_ui`.
- Expected: the hash is only in the Secret, and the pod gets it as a variable. A second run changes nothing. A user without a section goes out of the Secret.
- Manual check: in a kind cluster, a user logged in as viewer, became an administrator with the old password, and then lost the access. A run without a change did not restart the pod (Kubernetes 1.36, Helm 3.22, x86_64, 2026-12-30).

### T-339 Live check: more users on a new server
- Script: `MODE=users e2e/installer-e2e.sh`.
- Expected: two additional users log in with their roles, and a wrong password is refused. A second run does not restart the bridge. A new role without a password file keeps the password. A user without a section cannot log in any more. No password is in a file of the host.
- Result: passed on Rocky Linux 9.9 (x86_64 container without SELinux, Podman 5.8.2, 2026-12-30).

### T-340 Add local users in the web UI
- Class: `ui.LocalUsersIT`, the methods with the comment `T-340`. A user `ops` (admin) is in the configuration.
- Expected: an added user logs in with the role, also with small letters in place of capital letters. The database has only the bcrypt hash, and the audit log has no password. The bridge refuses a name that exists, a wrong name and a short password. It also refuses a password of more than 72 bytes, and a password that is the user name.
- Class: `idempotency.DatabaseMigrationIT`, method `userNamesDoNotDependOnTheLanguageOfTheDatabase`. Expected: in a Turkish database, the bridge finds a user with the letter I in the name, and refuses a second user with this name.

### T-341 Change, block and delete local users
- Class: `ui.LocalUsersIT`, the methods with the comment `T-341`.
- Expected: a new role, a new password, a block and a deletion each end the open sessions of this user with the next request. Other users stay logged in. A background refresh gets 401. A new user with the name of a deleted user does not get the old session. The web UI cannot change users of the configuration, and they have priority. An admin cannot change the own role, or block or delete the own user. Viewers and operators have no access, and each form needs a CSRF token. If the bridge cannot write the audit log, the change does not stay.

### T-342 Test the access of a local user
- Class: `ui.LocalUsersIT`, method `theTestOfALocalUserTellsTheResultWithoutALogin`.
- Expected: the test tells whether the login works, the password is wrong, the user is blocked, or the user does not exist. After 5 wrong passwords, the test is locked, but the login of the user still works.

### T-343 The test of groups and the login give the same role
- Class: `ui.OidcRoleMapperTest`, method `theTestOfGroupsGivesTheSameRoleAsTheLogin`.
- Expected: for each list of groups, the test gives the highest role that the login gives.
- Class: `ui.LocalUsersIT`, method `aTestWithTooManyGroupsGivesNoResultForTheRole`. Expected: with more than 500 groups, the test gives an error and no role.

### T-344 External users on the page "Users"
- Class: `ui.OidcLoginIT`, method `adminsSeeTheGroupsOfTheLastLoginAndCanTestGroups`, with Keycloak.
- Expected: the page shows each external user one time, with the groups and the role of the last login. A user whom the bridge refused shows "no role". The test of groups tells the role, and which group gives it.

### T-345 Live check: the page "Users" in a browser
- Bridge jar with PostgreSQL, RabbitMQ and Keycloak 26.4, `config/dev-local.yml` and `config/dev-oidc.yml`. Playwright in Chromium did the steps.
- Steps: log in as `kate`, `gus`, `pat` and `nora` through Keycloak. As `ada`, add two users, block one while this user is logged in, and use both tests.
- Expected: the blocked user sees the login page with "An administrator changed your user". The tests show the correct results, also in dark mode. There is no violation of the Content Security Policy.
- Result: passed (2026-12-30).

### T-346 A killed run on Kubernetes keeps the passwords of the old pod
- Class: `deploy/installer/tests/test_omb_install_kubernetes.KubernetesFailureTest`, method `test_a_killed_run_keeps_the_passwords_of_the_old_pod`.
- Expected: during the change, the Secret has the new passwords and also those that only the old pod needs. The next run goes back without a wait, installs the new settings, and then removes the old passwords.
- Manual check: passed in a kind cluster (Kubernetes 1.36, Helm 3.22, x86_64, 2026-12-30). The first run removed a user and was killed before Helm started. A new pod with the old settings became ready. A second run with a wrong database password was killed during the Helm upgrade. The next run with the correct password was successful, and the login of the removed user was refused.

### T-347 Live check: a run on Linux that is killed before the restart
- Script: `MODE=users e2e/installer-e2e.sh`. The unit test is `UsersTest.test_the_run_after_a_failure_restarts_the_bridge`.
- Expected: the run writes a lower role of a user and is killed before the restart, thus the user still has the old role. The next run restarts the bridge, and the user has the new role. After a successful run, a run without a change does not restart the bridge.
- Result: passed on Rocky Linux 9.9 (x86_64 container without SELinux, Podman 5.8.2, 2026-12-30).

### T-380 HTTPS in the role
- Class: `deploy/ansible/tests/test_omb_rhel.QuadletUnitTest`, methods with the comment `T-380`.
- Expected: without a certificate, the units do not change. With a certificate, the web port uses HTTPS with TLS 1.2 and 1.3, and the management port stays HTTP. The key is only a Podman secret that the user of the container can read. Without HTTPS, the role removes the certificate and the key, but not a file of the user with the same name. The units of version 8 have the same settings.
- First run: failed. The role had no variables for HTTPS.

### T-381 The certificate and the answers for HTTPS
- Class: `deploy/installer/tests/test_omb_install.CertificateTest`. It uses the real program `openssl`.
- Expected: an answer file without `https` keeps HTTP, and version 0.6 can read the saved answers. The default port with HTTPS is 8443. The installer refuses a wrong key, a key with a password, an expired certificate and a file without a certificate. The self-signed certificate has all names and addresses, 825 days, and cannot sign other certificates. A key in the certificate file does not go into the readable file on the host.

### T-382 HTTPS on the bridge host
- Class: `deploy/installer/tests/test_omb_install.HttpsTest`.
- Expected: `install` keeps the self-signed certificate until fewer than 90 days remain or a name is missing. The installer installs `openssl` only when it makes a certificate. The questions suggest HTTPS only for a new installation. The plan shows when a run replaces your certificate, also when its key is missing, or removes HTTPS. `update` always keeps the certificate, and stops before the first change when the key is missing or does not agree with the certificate. `install` then makes a new certificate. `status` shows the last day. `uninstall` removes the key. A variable `WEB_TLS_KEY` of version 0.6 stays, because the key has a different Podman secret.

### T-383 Your own certificate over SSH
- Class: `deploy/installer/tests/test_omb_install.RemoteTest`, method `test_your_certificate_goes_to_the_host_and_the_key_only_through_the_input`.
- Expected: the certificate goes to the host with the installer. The key goes only through the encrypted input of `ssh`, not into a file or a command line. Password files and keys in the folder of the installer do not go to the host.

### T-384 HTTPS in the bridge
- Class: `HttpsIT`, with the settings that the role writes.
- Expected: the login page uses HTTPS, the session cookie has `Secure`, and the page has the header HSTS. HTTP on the same port gives the error 400 and no page. The health check on the management port stays HTTP. The metric `omb_tls_certificate_expiry_seconds` has the certificate of the web UI.

### T-385 Live check: only HTTPS on a new server
- Script: `MODE=https e2e/installer-e2e.sh`. T-297 and T-306 also use HTTPS with your own certificate now.
- Expected: `curl` trusts only the certificate of the host and gets the login page. A message goes through a route that the API makes over HTTPS. There is no HTTP port, and the key is in no file of the host outside the Podman secrets. A run without a change does not restart the bridge. A failed update and a correct update keep the certificate. A wrong key stops before the first change. A certificate of an internal CA works, and the way back to HTTP removes the certificate and the key.
- First run on Rocky Linux 10: failed. With crun 1.31, a container with a read-only root filesystem and a secret in `/run/secrets` does not start. The key is now directly in `/run`.
- Result (2026-12-30): passed on Rocky Linux 8.10, 9.9 and 10.3 and on Ubuntu 26.04 (x86_64 containers). The run was repeated with the additional users of the web UI (T-336) and passed on the same systems. T-293 to T-297, T-303 to T-306, T-326, T-339 and T-347 passed on Rocky Linux 9.9. SELinux is not enforcing in these containers. The run on a VM with SELinux is open.

## Message history

### T-360 A failed history write does not stop a delivery
- Class: `history.MessageHistoryTest`, methods `aFailedWriteIsCountedAndDoesNotThrow`, `aHangingWriteStopsAfterTheTimeout`, `aWriteAfterCloseIsCounted` and `textsFitTheColumns`.
- Expected: a database error, a database that does not answer and a stopped bridge cause no exception. The counter `omb_message_history_failed_total` increases by 1 for each record. The delay is not longer than the write timeout. A long id and the character 0 do not make a write fail.

### T-361 Settings of the message history
- Class: `history.MessageHistoryTest`, methods `theHistoryCanBeSwitchedOff` and `settings`.
- Expected: `enabled: false` makes no database connection. The defaults are 90 days, 2 seconds and no log. A retention or a write timeout that is not positive is refused.

### T-362 Records for each source and each target
- Classes: `history.MessageHistoryIT`, methods `ibmMqToRabbitMqAndFiltered`, `rabbitMqToIbmMqAndDuplicate` and `smbAsTargetAndAsSource`, and `history.MessageHistoryServiceBusIT`.
- Expected: `received` and then `delivered`, `filtered` or `duplicate`, with the correct ids, endpoints, size and attempts. IBM MQ as target gives the new message id. A long file name stays readable. A Service Bus message keeps its correlation id.
- First run: failed without the records in the routes.

### T-363 Records of a dead letter
- Class: `history.MessageHistoryIT`, methods `deadLetterResendAndDelete` and `deadLetterOnAnSmbShare`.
- Expected: `dead-lettered` has 3 attempts and the id of the dead letter. `resent` and `deleted` have the user name and the ids of the message. The record of the resend has the new id, and the bridge reads the message with this id.
- Method `deadLetterOnAnSmbShare`: the file name is the id of the dead letter. If two dead letters have the same file name, the record of the deletion has the ids of the newer message. The log gets the same record as the database.
- First run of this method: failed. The record had an id that the share does not know.

### T-364 No message content in the history
- Classes: `history.MessageHistoryIT`, method `theHistoryHasNoMessageContent`, and `bridge.RouteHistoryTest`, method `theErrorTypeHasNoText`.
- Expected: after a failed transform, no column has a part of the body, a header value or the error text.

### T-365 A message without a result
- Class: `history.MessageHistoryIT`, method `aWaitingMessageHasNoResultUntilTheTargetIsBack`.
- Expected: while the target is missing, the message has only `received`. Then `delivered` follows with more than one attempt.

### T-366 Expired dead letters
- Class: `history.MessageHistoryIT`, method `expiredDeadLettersAreRecorded`.
- Expected: the record has the event `expired` and the user `system`, also for a dead letter that is older than the history.

### T-367 Old records are deleted
- Class: `history.MessageHistoryCleanupIT`.
- Expected: records with an age of 91 days are deleted, in more than one batch. Records with an age of 89 days stay.

### T-368 The target in the records
- Class: `bridge.RouteHistoryTest`, method `describesTheTarget`.
- Expected: a RabbitMQ target shows its queue, or its exchange and routing key, and a named connection.

### T-369 Rights on the history table
- Class: `idempotency.DatabaseMigrationIT`, method `withAMigrationUserTheBridgeUserCannotChangeTheAuditLog`.
- Expected: with a migration user, the user of the bridge can add and delete records, but not change them.

### T-370 Helm chart: message history
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_message_history_settings` and `test_history_alert_fires_when_the_bridge_could_not_write_a_record`.
- Expected: without values, the chart sets no environment variable. Thus settings in `config` apply. The alert `OmbMessageHistoryGap` starts when the counter increases.

### T-371 Helm chart: labels of the alert rules
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_labels_of_the_alert_rules`.
- Expected: labels in `metrics.prometheusRule.labels` do not change the rules.
- First run: failed. The chart gave an error, because a rule was inside the label block.

### T-372 Delivery while the history fails
- Class: `history.MessageHistoryFailureIT`.
- Expected: with a missing table and with a locked table, the bridge delivers each message one time and in order. The counter has the exact number of missing records. The history works again without a restart.
- First run: failed. Writes that hung used all connections of the database pool, and the delivery stopped. Now the history uses a maximum of 2 connections.

### T-373 The history does not cause duplicates after a crash
- Class: `history.MessageHistoryFailureIT`.
- Expected: when the bridge writes the result, the id for the duplicate check is already in the database. A slow history write thus does not make the time longer in which a crash causes a duplicate.
- First run: failed. The bridge wrote the result before it stored the id. The live test T-374 showed the problem.

### T-374 Live test: load and hard crashes with the message history
- Script: `dev/loadtest/loadtest.py`, with all three pairs of test routes. The history was on in one half of the runs and off in the other half.
- Load: four runs of 35 seconds with bursts of 150 messages for each pair. No message was lost or duplicate. The median latency with the history was up to 14 percent higher than without it.
- Hard crashes: four runs of 65 seconds. Each run stopped the bridge three times with SIGKILL and had 1347 messages.
- Result of the crashes: no message was lost or out of order. The two runs with the history had 2 duplicates in total. The two runs without the history also had 2 duplicates.
- Limit: a hard crash can cause a duplicate when the target has the message, but the bridge did not store the id yet. The history does not remove this limit, but it shows the message with two `received` records.

### T-375 Filters of the message history
- Class: `ui.MessageHistoryPageIT`, `filters`, `searchPage`, `receiptTime`, `sameDeadLetterInTwoRoutes` and `nulCharacter`.
- Expected: the filters for route, time, text and result find the correct messages. The characters `%`, `_` and `\` in the text have no special meaning. An ID with HTML code shows as text. A wrong value in the address gives an error message and the status 400.
- Expected for details: a search for an ID at the target shows the time of the receipt, not the time of the delivery. Dead letters with the same file name in two routes stay separate. A NUL character in the text does not stop the search.
- First run: `receiptTime`, `sameDeadLetterInTwoRoutes` and `nulCharacter` failed. The automatic review of the pull request found the problems.

### T-376 Pages of the message history
- Class: `ui.MessageHistoryPageIT`, `pages`.
- Expected: 250 messages with the same time are on three pages, and each message is on exactly one page.

### T-377 All records of one message
- Class: `ui.MessageHistoryPageIT`, `oneMessage` and `slowDatabase`.
- Expected: the page shows the records in their sequence, also the resend and its user. It shows the same message in the next route and after a resend. An unknown message gives the status 404. If the search for messages with the same ID takes too long, the page still shows the records.
- First run: `slowDatabase` failed. The page gave an internal error.

### T-378 CSV export of the message history
- Class: `ui.MessageHistoryPageIT`, `export` and `largeExport`.
- Expected: the file has the same messages as the page. A cell that starts with `=` gets an apostrophe. With more than 100,000 messages, the file has the newest 100,000, and its name ends with `-incomplete`.
- First run: `largeExport` failed. PostgreSQL used a slow plan for each part of the file. Now it makes a plan for each search, and the export needs seconds.
- Measurement with 900,000 messages: the filter for dead letters over all routes needs 0.1 seconds. Before the correction, a filter for one result needed 13 seconds.

### T-379 Role and audit log of the message history
- Class: `ui.MessageHistoryPageIT`, `roleAndAuditLog`.
- Expected: the role `viewer` sees no link and gets the status 403. The audit log has one entry with the filters for each search, view and export.

## SFTP servers

The tests use `support/SftpServer.java`. It starts a real OpenSSH server (image `atmoz/sftp:alpine`) one
time for each test JVM. The user `omb` signs in with a password, an RSA key, or an Ed25519 key with a password.

### T-387 Settings of an SFTP connection
- Class: `config.SftpConfigTest`, `aConnectionNeedsACredentialAndAValidHostKey`.
- Expected: a connection needs a password or a private key, and a correct `host-key`. A fingerprint or a key with a host name gives a clear error. The text form of a connection never shows the password.

### T-388 Settings of an SFTP endpoint
- Class: `config.SftpConfigTest`, `anEndpointNeedsAConnectionAndASafeDirectory` and `twoRoutesCannotShareADeadLetterDirectory`.
- Expected: the bridge refuses `..` and `?` in a directory, a `stable-for` of less than one second, and a connection that does not exist. Two routes cannot use the same dead-letter directory, also if its path has a different form.

### T-389 SFTP in YAML, JSON and the schema
- Classes: `config.SftpConfigTest`, `theConfigurationReadsBackUnchanged`, and `config.ConfigSchemaTest`.
- Expected: YAML and JSON keep all settings. The JSON schema has the same settings as the code.

### T-390 Passwords and key files of SFTP connections
- Class: `config.SftpConfigTest`, `passwordsAreReferencesAndTheKeyFileExists`.
- Expected: a stored configuration refuses a plain password and a key file that does not exist.

### T-391 Login and host key
- Class: `files.SftpFileShareIT`, `signsInWithAPasswordOrAKeyForEachTypeOfHostKey` and `refusesAServerWithAnotherHostKeyAndShowsItsFingerprint`.
- Expected: each login works with an Ed25519 and an RSA host key. If the host key is different, the bridge refuses the server and shows the fingerprint that `ssh-keygen` shows.

### T-392 Access to files
- Class: `files.SftpFileShareIT`, `listsReadsAndDeletesFiles`.
- Expected: names with spaces, `#`, `%` and letters that are not ASCII work. The deletion of a folder deletes a link in it, but not the folder that the link shows.

### T-393 Health of SFTP servers
- Class: `ui.SftpHealthIndicatorIT`.
- Expected: the status shows each server. The bridge signs in again only after 30 seconds.

### T-394 SFTP source
- Class: `bridge.SftpBridgeIT`, `readsFilesInOrderAndMovesThemToTheDoneFolder`.
- Expected: the files come in the order of time and name. The bridge ignores hidden files and moves the other files to `.done/<day>/<hour>`. A new file with the same name is a new message.

### T-395 SFTP target
- Class: `bridge.SftpBridgeIT`, `writesFilesAndParksAFileNameThatLeavesTheDirectory`.
- Expected: the bridge writes into an absolute directory with special characters, and it replaces a file with the same name. A file name with `..` goes to the dead-letter directory immediately, and its name there is `%2E.%2F..%2Fescape.txt`.
- First run: failed. The component of Camel made the absolute path relative, and the files went to a wrong folder. The list of host key algorithms also applied to the key of the user, so the login with a key failed. Later, the review of the pull request found that a directory name with `{` or `|` stopped the route. The test now uses such a name.

### T-396 Dead letters on an SFTP server
- Class: `bridge.SftpBridgeIT`, `parksFilesAndResendsThemToTheSource`.
- Expected: a file that the bridge cannot deliver goes to the dead-letter directory. After a resend, the route delivers it, and the dead-letter directory is empty.

### T-397 Server with an unknown host key
- Class: `bridge.SftpBridgeIT`, `refusesAServerWithAnotherHostKey`.
- Expected: the route reads no file. The overview shows `DOWN`, and the connection test shows the fingerprint.

### T-398 Broken SFTP connections
- Class: `bridge.SftpBridgeIT`, `keepsAllFilesAndTheirOrderWhenTheServerEndsTheConnections`.
- Expected: the server ends all connections three times during a burst of 30 files. Each file arrives one time and in order.

### T-399 `done-retention` on an SFTP server
- Class: `bridge.SftpBridgeIT`, `deletesOldMovedFiles`.
- Expected: the bridge deletes old day folders and keeps other folders.

### T-400 SFTP to SMB
- Class: `bridge.SftpBridgeIT`, `movesAFileToAnSmbShare`.
- Expected: the file has the same name and content on the SMB share.

### T-401 Passwords and file names in SFTP endpoints
- Class: `bridge.SftpUriTest`.
- Expected: passwords with special characters stay the same. File names that leave the target directory are message errors. An IPv6 address keeps its port. The route and the connection test refuse a password that Camel changes, for example with `{{`. The error does not show the password.
- First run: failed. The review of the pull request asked for brackets around the address. But Camel encoded the brackets, so the bridge connected to port 22.

### T-402 SFTP in the configuration editor
- Class: `configstore.ConfigEditorIT`, `sftpConnectionsAndEndpointsCanBeEditedWithTheForms`.
- Expected: the forms add, change and remove a connection and a route. A connection without `host-key` shows an error and keeps the other fields.

### T-403 Live check: SFTP servers
- Setup: the packaged bridge in database mode, and the SFTP server of `docker-compose.yml`. Each route reads and writes on the server.
- Load: 300 files, with three files in each second of the file time. The server was frozen for 55 seconds after 36 files.
- Result: passed. The bridge continued 4 seconds after the freeze at the latest. All 300 files arrived one time and in order.
- A longer freeze: the bridge ended the connection after 46 seconds. A new file arrived 2 seconds after the freeze.
- Web UI: the form, the connection test with a wrong host key, and the resend of a dead letter passed.
- Container image: a login with an encrypted Ed25519 key and the transfer of a file passed.
- Login with only a private key (2027-01-02): the user had no password on the server. The bridge moved 3 files, and the log of the server showed `Accepted publickey`. With a different key, the connection test failed.

### T-404 Dead letters in a folder with each file name and content
- Classes: `bridge.SftpBridgeIT` (`handlesDeadLettersWithEachFileNameAndContent`, `parksAFileOnAnSmbShareThatDoesNotAllowItsName`, `doesNotShowTheTargetOfALinkInTheDeadLetterFolder`) and `bridge.SftpUriTest`.
- File names: one with the characters `ä?;%`, and two that start with `position-`.
- Expected: the download link, the resend and the retention work for these files. A resend does not change a file that is not valid UTF-8. An id with a path to another folder gives an error.
- SMB dead-letter folder: the file `report_10:30.csv` gets the name `report_10%3A30.csv`. At first this failed, because Camel used the source name for the temporary file.
- Names: `a/b` and `a%2Fb` get different names. A name that is too long gets a hash, and the extension stays. A name that already looks like a shortened name also changes, so it cannot replace a different dead letter.
- Symbolic links: the list does not show a link, and a request for its name gives an error.
- Cause: the review of the pull request found that the bridge listed these files but refused their names. It also changed binary files in a resend, for SMB too.
