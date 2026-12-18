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
| PostgreSQL | `postgres:18.7` | database `omb`, user `omb` (duplicate detection) |

At start-up it also defines the IBM MQ queues `DEV.OMB.IN`, `DEV.OMB.OUT`, `DEV.OMB.LATE`,
`DEV.OMB.POISON`, `DEV.OMB.DLQ`, `DEV.OMB.MQSTR`, `DEV.OMB.JMS` and `DEV.OMB.DEDUP` with `runmqsc` (the developer image authorises user `app` for `DEV.**`).

Bridge tests observe the bridge only from the outside: `support/BrokerClient.java` puts and
gets messages with its own IBM MQ JMS and RabbitMQ connections, independent of the code under test.
Each bridge test class gets its own Spring context with one route (`@DirtiesContext`), so routes
of different classes never compete for the same queue.

The test SMB share is registered as connection `test` (`omb.smb.test.*`). `BrokerClient` writes,
lists and reads files on it with its own smbj client.

Tests of named RabbitMQ and IBM MQ connections also use `support/SecondBrokers.java`: a second
RabbitMQ broker and a second IBM MQ queue manager `QM2` (same images), with the QM2 queues
`DEV.OMB.NC.OUT`, `DEV.OMB.NC.POISON`, `DEV.OMB.NC.DLQ` and `DEV.OMB.NC.RELOAD`. `BrokerClient`
can be created for them, so tests check on which broker a message arrived.

Tests of the Azure Service Bus connector use `support/ServiceBusInfrastructure.java`, which starts the
official emulator `mcr.microsoft.com/azure-messaging/servicebus-emulator:latest` with SQL Server
`mcr.microsoft.com/mssql/server:2022-latest` once per test JVM, only when such a test runs. The emulator
cannot create entities at runtime; queues, topics and subscriptions come from
`src/test/resources/servicebus/emulator-config.json`: `sb.in`, `sb.out` (duplicate detection, 5 minutes,
the emulator's maximum), `sb.lock` (5 s lock, one delivery allowed), `sb.session.in`, `sb.session.out` and `sb.session.dl`
(sessions), `sb.dlq` (duplicate detection, two deliveries allowed), `sb.dlq.topic` (two deliveries), `sb.dl.src`, topic `sb.topic` with subscriptions `omb` and `check`, topic `sb.topic.dl` with subscription `omb`. It is registered as connection `test`
(`omb.servicebus.test.connection-string`, a reference to the variable that holds the emulator's
connection string).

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
- Steps: start the app on a random port; GET `/actuator/health` on the management port as a local admin (HTTP Basic); parse the JSON.
- Expected: `status`, `components.rabbit.status` and `components.jms.status` are `UP`; `components.jms.details.provider` contains `IBM MQ`.

### T-05 Route configuration validation (unit test)
- Class: `config.BridgeRouteValidationTest` (16 tests)
- Proves: incomplete or dangerous route definitions are rejected at start-up instead of silently losing messages.
- Cases: complete route gets defaults (retry forever, 1 s initial delay, 1 min max delay, no dead letter); missing id; missing source or target (message names the route); IBM MQ endpoint without queue; RabbitMQ endpoint without queue or routing key; finite retries without dead-letter endpoint; duplicate route ids; IBM MQ endpoints default to `message-format: mqstr` and accept `jms`; `message-format` on a RabbitMQ endpoint is rejected; SMB endpoint without connection or directory; SMB source defaults to `after-read: move`; route referencing an undefined SMB connection (message names route and connection); SMB connection without host, share or username, default port 445; route ids with characters other than letters, digits, `.`, `_`, `-` or longer than 100 characters; `stable-for` only on SMB sources (not on targets, dead letters or other endpoint types) and not negative; `retention` only on dead-letter endpoints and positive; `done-retention` only on SMB sources with `after-read: move` and at least `1d` (T-220).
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
- Expected: `omb.poison` receives only `world`; `DEV.OMB.DLQ` receives `bad` unchanged (original message, not a partially processed one). Since PR #25 the failing transform is a message error, so `bad` is parked after the first attempt instead of after the 2 retries.

### T-12 IBM MQ target writes plain MQSTR by default
- Class: `bridge.IbmMqMessageFormatIT.writesPlainMqstrWithoutRfh2ByDefault`
- Route: RabbitMQ `omb.fmt.mqstr` → `DEV.OMB.MQSTR` (no `message-format`, so default).
- Steps: publish raw bytes `grüße aus rabbitmq` without content type (as non-Java producers do); receive from `DEV.OMB.MQSTR` with MQMD read enabled.
- Expected: MQMD format `MQSTR` (no RFH2 header); body equals the sent text including umlauts (UTF-8).
- Mutation check (2026-12-09): with the MQSTR branch disabled, this test fails.

### T-13 IBM MQ target keeps JMS format when configured
- Class: `bridge.IbmMqMessageFormatIT.keepsJmsRfh2HeaderWhenConfigured`
- Route: RabbitMQ `omb.fmt.jms` → `DEV.OMB.JMS` with `message-format: jms`.
- Expected: MQMD format `MQHRF2`.

### T-14 Duplicates are delivered only once, ids stored in PostgreSQL
- Class: `bridge.DuplicateDetectionIT.deliversEachSourceMessageIdOnlyOnceAndStoresItPersistently`
- Route: RabbitMQ `omb.dedup` → `DEV.OMB.DEDUP`.
- Steps: publish `first` (id `id-1`), `duplicate of first` (id `id-1`), `second` (id `id-2`); try to receive 3 messages (timeout 10 s); query `CAMEL_MESSAGEPROCESSED`.
- Expected: exactly `first`, `second`; table holds `id-1`, `id-2` for processor `dedup`.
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
- Limitation: that a reader never sees a half-written file is ensured by writing under a hidden temporary name and renaming; the test checks that only complete files remain, not the intermediate state.

### T-20 `$simple{...}` file-name expressions from Spring configuration
- Class: `bridge.SmbFileNameIT.simpleExpressionsInSpringConfigurationAreEvaluatedByCamel`
- Route: RabbitMQ `omb.fn.dated` → SMB `test:/fn-dated`, `file-name: report-$simple{date:now:yyyy}-$simple{header.CamelSpringRabbitmqMessageId}.txt`.
- Steps: publish `annual report` with id `r7`.
- Expected: exactly one file `report-<current year>-r7.txt` with that content.

### T-21 Invalid SMB file name: message parked, not lost
- Class: `bridge.SmbFileNameIT.invalidFileNameIsRejectedAndMessageParkedInsteadOfLost`
- Route: RabbitMQ `omb.fn.bad` → SMB `test:/fn-bad`, `file-name: bad:name.txt`, 1 retry, dead letter RabbitMQ `omb.fn.dlq`.
- Expected: the message arrives in `omb.fn.dlq`; `fn-bad` contains no file.
- Background: found in the live check. `${date:now:...}` in Spring configuration became `now:...`; the colon made SMB write the content into an alternate data stream of an empty file, the message was acknowledged and the data was effectively lost. Before the fix this test failed.

### T-22 SMB file-name validation (unit test)
- Class: `bridge.SmbFileNameValidationTest#acceptsValidNames`, `#rejectsInvalidNames` (15 cases; T-124 adds more)
- Expected: names like `order-1.xml`, `Lieferschein 5001.txt`, `sub/dir/file.txt` are accepted; names containing `: * ? " < > | \`, a tab, or blank names are rejected.

### T-23 Health groups for Kubernetes probes
- Class: `ObservabilityIT.livenessIgnoresBrokersAndReadinessChecksThem`
- Expected: `/actuator/health/liveness` is `UP` and contains none of `rabbit`, `jms`, `db` (a broker outage must not restart the pod); `/actuator/health/readiness` is `UP` and contains `rabbit`, `jms` and `db`.

### T-24 Prometheus metrics per route
- Class: `ObservabilityIT.prometheusCountsDeliveredMessagesPerRoute`
- Route: RabbitMQ `omb.obs` → `DEV.OMB.OBS`.
- Steps: publish one message, receive it from IBM MQ, read `/actuator/prometheus`.
- Expected: `camel_exchanges_succeeded_total{...routeId="obs"...} 1.0` and JVM metrics (`jvm_memory_used_bytes`) are present.

### T-25 Helm chart render tests
- Script: `deploy/helm/omb/tests/test_chart.py` (13 tests, see also T-34, T-48 and T-118), run with `python3 -m unittest discover -s deploy/helm/omb/tests` (needs `helm`).
- Expected: `helm lint --strict` passes; one replica with `Recreate` strategy; `replicaCount=2` is refused with "replicaCount must be 1"; liveness, readiness and startup probes on the `management` port use the actuator health groups; routes come from a ConfigMap mounted at `/config` and loaded via `SPRING_CONFIG_ADDITIONAL_LOCATION`; passwords come from the (existing) Secret via `secretKeyRef`, never from the ConfigMap; pod runs as non-root with read-only root filesystem, no privilege escalation and an `emptyDir` for `/tmp`; Service carries Prometheus scrape annotations; `ServiceMonitor` only when enabled.

### T-26 to T-30 End-to-end test in kind
- Script: `e2e/kind-e2e.sh` (creates or reuses kind cluster `omb-e2e`, loads the images, deploys `e2e/infra.yaml` with RabbitMQ, IBM MQ, Samba and PostgreSQL, installs the chart with `e2e/values-e2e.yaml`).
- T-26: the chart installs and the bridge pod becomes ready.
- T-27: a message put to IBM MQ `DEV.QUEUE.1` with `amqsput` arrives upper-cased in RabbitMQ `e2e.out`.
- T-28: a RabbitMQ message becomes file `inbox/e2e-k8s-1.txt` on the share; a file uploaded to `outbox` arrives in `DEV.QUEUE.2` and is moved to `outbox/.done`.
- T-29: the bridge pod is deleted and 20 messages are published while it is gone; the new pod writes all 20 files, `e2e.in` ends empty, and there is never more than one bridge pod.
- T-30: RabbitMQ is scaled to 0; the bridge pod becomes not ready but is not restarted (restart count 0), and becomes ready again after RabbitMQ is back.

### T-31 RabbitMQ dead letter carries failure details and is counted
- Class: `bridge.DeadLetterDetailsIT.rabbitMqDeadLetterCarriesFailureDetailsAndIsCounted`
- Route `dli-rabbit`: RabbitMQ `omb.dli.in` → missing queue `omb.dli.missing`, 2 retries from 50 ms, dead letter RabbitMQ `omb.dli.dlq`. (Until PR #25 a failing transform caused the failure; that is now a message error, parked after one attempt, so a failure of the surroundings is used to test the retries.)
- Steps: check `/actuator/prometheus` shows `omb_dead_letters_total{route="dli-rabbit"} 0.0` before any failure; publish `bad`.
- Expected: `omb.dli.dlq` receives `bad` with headers `ombDeadLetterRoute=dli-rabbit`, `ombDeadLetterSource=rabbitmq:omb.dli.in`, `ombDeadLetterAttempts=3`, `ombDeadLetterKind=retries-exhausted`, `ombDeadLetterReason` containing `unroutable`, `ombDeadLetterFailedAt` between test start and now; the counter becomes `1.0`.
- First run before the implementation: failed (no metric, no headers). The first implementation reported `ombDeadLetterAttempts=1`, because `useOriginalMessage()` drops the redelivery header; the count is now kept in an exchange property.

### T-32 IBM MQ dead letter carries failure details as message properties
- Class: `bridge.DeadLetterDetailsIT.ibmMqDeadLetterCarriesFailureDetailsAsMessageProperties`
- Route `dli-mq`: RabbitMQ `omb.dli.mq.in` → missing queue `omb.dli.missing`, 1 retry, dead letter IBM MQ `DEV.OMB.DLQINFO` (default `message-format`, i.e. mqstr).
- Steps: publish `oops`; receive from `DEV.OMB.DLQINFO` with JMS and read all properties.
- Expected: body `oops`; properties `ombDeadLetterRoute=dli-mq`, `ombDeadLetterSource=rabbitmq:omb.dli.mq.in`, `ombDeadLetterAttempts=2`, `ombDeadLetterKind=retries-exhausted`, `ombDeadLetterReason` containing `unroutable`.
- Background: with plain MQSTR (`targetClient=1`, also tried `messageBody=1`) IBM MQ dropped all properties; the test failed until IBM MQ dead letters were written in JMS format.

### T-33 Dead-letter details (unit test)
- Class: `bridge.DeadLetterDetailsTest` (3 tests)
- Expected: sources are described as `ibmmq:<queue>`, `rabbitmq:<queue>`, `smb:<connection>:<directory>`; the reason is `<exception class>: <message>`, `unknown` without exception, and is cut to 1000 characters ending in `...`; an IBM MQ dead-letter endpoint is switched to JMS format, other endpoints stay unchanged.

### T-34 Dead-letter alert rule (chart test)
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_dead_letter_alert_is_optional_and_fires_on_any_new_dead_letter`
- Expected: no PrometheusRule by default; with `metrics.prometheusRule.enabled=true` alert `OmbDeadLetters` uses `increase(omb_dead_letters_total[...]) > 0`, severity `warning`, and names the route in its summary. Failed before the template existed.

### T-35 to T-38 Dead letters: list, resend, delete
- Class: `deadletter.DeadLetterResendIT` (4 tests)
- Routes: `rs-rabbit` (RabbitMQ → missing RabbitMQ queue, dead letter RabbitMQ), `rs-mq` (IBM MQ → missing RabbitMQ queue, dead letter IBM MQ), `rs-smb` (SMB `rs-in` → missing RabbitMQ queue, dead letter SMB `rs-dlq`); 1 retry each.
- T-35 `rabbitMqDeadLettersAreListedResentAndDeleted`: two messages are parked; listing twice returns the same ids in the same order (listing removes nothing); after declaring the target queue, resending the first delivers exactly `first`, deleting the second removes it without delivery; the dead-letter queue is then empty, and resending a deleted id fails with `DeadLetterNotFoundException`.
- T-36 `ibmMqDeadLetterIsResentToTheSourceQueue`: the parked message shows `ombDeadLetterSource=ibmmq:DEV.OMB.RS.IN`; after resend it is delivered and the dead-letter queue is empty.
- T-37 `smbDeadLetterFileIsResentToTheSourceDirectoryUnderItsName`: the dead letter is listed as `order-1.txt`; after resend the file is delivered, is gone from `rs-dlq` and appears in `rs-in/.done/<today>` under its original name.
- T-38 `unknownRoutesAndRoutesWithoutDeadLetterAreRejected`: unknown route → `DeadLetterNotFoundException`; id `../etc/passwd` → `IllegalArgumentException` (no path traversal or JMS selector injection).
- Found while writing: listing RabbitMQ dead letters left them unacknowledged, because Spring caches channels and closing a cached channel does not return the messages; they are now rejected with requeue explicitly (T-35 failed before).

### T-39 to T-44 Web UI
- Class: `ui.WebUiIT` (6 tests, MockMvc against the full application); route `ui-rabbit` (RabbitMQ → initially missing queue, dead letter RabbitMQ `omb.ui.dlq`); local users `vera` (viewer, bcrypt hash) and `olga` (operator, `{noop}`).
- T-39 `anonymousUsersMustLogIn`: `/` redirects to `/login`; the login page has the form. (Probes and metrics moved to the management port: T-04, T-23, T-129.)
- T-40 `localUsersLogInWithHashedOrPlainPasswordsAndWrongPasswordsFail`: both users log in with their roles; wrong password and unknown user are refused.
- T-41 `viewerSeesRoutesAndConnectionsButCannotOperate`: overview shows route, source, target, `Started` and the connections; stop (403), dead letters (403) and audit log (403) are refused; the route keeps running.
- T-42 `operatorStopsAndStartsARouteThatStaysStoppedAcrossRestartsAndIsAudited`: POST without CSRF token is refused; stop → Camel status `Stopped` and `OMB_ROUTE_STATE.stopped = true`; start → `Started` and `false`; audit log has `route.stop`, `route.start` by `olga`.
- T-43 `operatorReviewsResendsAndDeletesDeadLettersAndAdminSeesTheAuditLog`: dead-letter page shows both messages with reason; the overview counts them as dead letters, not as delivered (found in the live check: Camel counts a dead-lettered message as a completed exchange, so the first version showed it as delivered); resend delivers `keep me`, delete removes `drop me`; the admin's audit page lists both actions with user and ids.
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
- Expected: the login page offers "Log in with Keycloak"; `kate` (realm role `omb-operator`) logs in through the Keycloak login form and sees the overview as operator with a Stop button; `nora` (no bridge role) is authenticated by Keycloak but gets 403 from the bridge.

### T-48 Web UI settings in the Helm chart (chart tests)
- Script: `deploy/helm/omb/tests/test_chart.py`, tests `test_web_ui_*` and `test_created_secret_holds_the_oidc_client_secret`
- Expected: local users are read from the Secret named in `ui.usersSecret` (mounted at `/config-users`, added to `SPRING_CONFIG_ADDITIONAL_LOCATION`); OIDC settings become `SPRING_SECURITY_OAUTH2_CLIENT_*_SSO_*` and `OMB_UI_OIDC_*` variables, the client secret comes from the Secret; OIDC without issuer or client id is refused; the chart-created Secret holds `OIDC_CLIENT_SECRET`.

### T-49 Configuration as YAML or JSON (unit test)
- Class: `config.ConfigCodecTest` (10 tests)
- Expected: the same configuration read from YAML and JSON is equal; writing and reading again gives the same text (canonical form without defaults); unknown keys are reported with their path and the allowed keys (`omb.routes[0].taget: unknown setting (allowed: ...)`); model errors name the property; syntax errors and documents without the root key `omb` are reported; `omb: {}` is an empty configuration; `config/example-routes.yml` and `e2e/values-e2e.yaml` can be read; YAML tags that would create objects are refused; a seed file (Spring `application.yml`) contributes only `omb.routes` and `omb.smb`, and its unknown keys under routes are still reported; Service Bus connections (connection string or namespace) and endpoints (topic, subscription, `sessions: true`) are read and written, `sessions: false` is left out.

### T-50 Rules for stored configuration (unit test)
- Class: `config.ConfigRulesTest` (7 tests)
- Expected: SMB passwords must be empty or a reference such as `${OMB_SMB_NAS_PASSWORD}` (a plain password gives an error that names the reference to write); the referenced variable must exist; references are resolved for the running bridge; plain passwords are masked as `******` on export; `${...}` in host, queue and other names is refused, while Camel expressions in `filter` and `file-name` may use it. Service Bus connection strings follow the same rules as passwords (reference required, variable must exist, resolved, masked); a namespace (Entra ID) needs no secret.

### T-51 JSON schema (unit test)
- Class: `config.ConfigSchemaTest` (4 tests)
- Expected: the example configurations and the canonical output are valid against `config-schema/omb-config.schema.json`; documents with unknown keys, wrong types or missing required endpoint fields are invalid; the schema's properties match the record components of the configuration model, so schema and code cannot drift apart; a Service Bus endpoint needs a connection and either a queue or a topic, a Service Bus connection either a connection string or a namespace.

### T-52 Which routes a change touches (unit test)
- Class: `configstore.RouteChangesTest` (3 tests)
- Expected: identical configurations have no changes; a changed SMB connection changes only the routes that use it, an unused connection none; added, changed and removed routes are listed separately (`added: new`, `changed: plain`, `removed: to-nas`).

### T-53 to T-59 Database mode: seed, validate, apply without restart, roll back, restore
- Class: `configstore.ConfigReloadIT` (7 ordered tests), `omb.config.source=database`, seed `src/test/resources/config/reload-seed.yml` with routes `keep`, `change` and `remove` (with dead letter), table `OMB_CONFIG_VERSION` dropped before the start.
- T-53: the seed becomes version 1 (`system`, active); export starts with `omb:`; mode is `database`; route `change` delivers to `omb.cr.change.out1`.
- T-54: a typo (`taget`) gives 400 with `omb.routes[2].taget`; a plain SMB password makes validation fail with `omb.smb.nas.password`; still one version, route `remove` still exists.
- T-55: validating a JSON body gives `valid`, a unified diff (`-        queue: omb.cr.change.out1`, `+    - id: added`, ...) and the changes `added: added`, `changed: change`, `removed: remove`; nothing is stored.
- T-56: applying with a comment gives version 2; route `keep` is the same Camel route object (not restarted); `remove` and its dead-letter and resend routes are gone; messages flow on `change` (now to `out2`), `added` and `keep`, and nothing on the old targets; comment stored; audit entry `config.apply`.
- T-57: a change whose route cannot start (invalid Simple filter) gives 409 naming route `change`; no new version; audit entry with outcome `failed`; the previous route `change` delivers again.
- T-58: restoring version 1 gives version 3 with the same content and comment `restore of version 1`; route `remove` is back, `added` gone, `change` delivers to `out1`.
- T-59: operators get 403, anonymous requests 401 (no login redirect); a session request without CSRF token gets 403; HTTP Basic with a local admin works without CSRF token; `?format=json` and `/api/config/schema` answer 200; a wrong Basic password gives 401; the audit log holds the failed Basic login but no entry for each successful Basic request.

### T-60 File mode: read-only, passwords masked
- Class: `configstore.ConfigFileModeIT` (default `omb.config.source=file`, route `file-route` to the SMB test share)
- Expected: the export contains the route and `password: '******'` but not the password; mode is `file`; `PUT` gives 409 naming `omb.config.source=file`; validation still works.

### T-61 Configuration source in the Helm chart (chart tests)
- Script: `deploy/helm/omb/tests/test_chart.py`, tests `test_configuration_source_*`, `test_database_source_*`, `test_unknown_configuration_source_is_refused`
- Expected: default `OMB_CONFIG_SOURCE=file` without seed file; `configSource=database` sets `OMB_CONFIG_SOURCE=database` and `OMB_CONFIG_SEEDFILE=file:/config/application.yml`; other values are refused.

### T-62 Unsafe seed file stops the start
- Class: `configstore.ConfigSeedIT`, `omb.config.source=database`, seed `src/test/resources/config/unsafe-seed.yml` (plain-text SMB password), table `OMB_CONFIG_VERSION` dropped before the start.
- Expected: the start fails with a message naming the seed file and `omb.smb.nas.password`; no version is stored, so the next start is not blocked by a stored version it cannot run.

### T-63 Form editing of the draft (unit test)
- Class: `configstore.DraftEditorTest` (9 tests)
- Expected: a new route is appended and empty fields are left out; a changed route keeps its position, also when renamed; missing settings, duplicate ids and unknown fields give errors and leave the draft unchanged; a draft with errors must be fixed first; routes can be removed; the form fields of a route reproduce it exactly; SMB connections can be added, edited and removed, but not while a route uses them; the draft keeps its format (YAML or JSON); fields that do not belong to the endpoint type (the form sends all of them) are left out; Service Bus connections can be added, read back and removed (not while in use), and a route with a Service Bus topic source (subscription, sessions) and queue target can be saved and read back.

### T-64 Connection test
- Class: `configstore.ConnectionTesterIT`
- Expected: one result per endpoint in route order; an existing RabbitMQ queue, an existing exchange and an IBM MQ source queue are OK; a missing RabbitMQ queue (named in the detail), a missing IBM MQ target queue (`2085`), a missing exchange and SMB with a wrong password fail; a missing SMB target directory is OK with the note that it is created on first use.

### T-65 to T-70 Configuration editor in the web UI
- Class: `configstore.ConfigEditorIT` (7 ordered tests), database mode, seed `src/test/resources/config/editor-seed.yml`.
- T-65: admins see the editor with mode, active version, draft, route table, *Apply* and export links, and *Configuration* in the navigation; operators get 403 and no link.
- T-66: the page lists Service Bus connections; the Service Bus connection form adds one with a namespace (shown as "Entra ID, ..."); the route form offers type `servicebus`, topic, subscription, sessions and the connection; a Service Bus route is saved to the draft; the connection form is prefilled. The route form is prefilled from the draft; saving adds a route to the draft; a route without source queue shows errors and changes nothing; removing a route changes the draft; nothing is stored or started.
- T-67: validation shows the error path for a typo, or the changes and a coloured diff; the draft can be switched to JSON.
- T-68: the connection test reports the missing target queue as not found.
- T-69: *Apply* with a comment redirects with "Version 2 is active: added: ed-two"; the new route delivers; a draft with errors is shown again with the errors and no version is stored.
- T-70: the version list shows the comment; version 2 shows its diff and no *Restore* (it is active); version 1 can be restored, giving version 3 without route `ed-two`.

### T-71 Configuration editor in file mode
- Class: `configstore.ConfigFileModeIT`, test `theEditorValidatesButCannotApply`
- Expected: the page says *Files · read-only*, shows the draft with masked password and *Validate*, but no *Apply*; posting to `/config/apply` shows the error naming `omb.config.source=file`.

### T-72 SMB source waits for stable files (unit test)
- Class: `bridge.SmbSourceUriTest` (2 tests)
- Expected: without `stable-for` the SMB source reads files unchanged for 1000 ms; with `stable-for: 30s` it uses 30000 ms; the read-lock timeout is always 10 s longer than that, because Camel would otherwise never read the file.

### T-73 SMB source honours stable-for
- Class: `bridge.SmbStableForIT`, route `slow-files` (SMB `slow` → RabbitMQ `omb.slow.files`) with `stable-for: 5s`
- Expected: a new file is not delivered within 3 s, but is delivered within 15 s and not before 5 s after it was written. Mutation check: with the minimum age fixed at 1000 ms the test fails.

### T-74 Dead-letter retention
- Class: `deadletter.DeadLetterRetentionIT`, four routes that fail into dead letters: RabbitMQ, IBM MQ (`DEV.OMB.RT.DLQ`) and SMB (`rt-dlq`) with `retention: 3s`, and `rt-keep` (RabbitMQ) without retention; the job's own schedule is set to 1 h and the test runs it.
- Expected: one dead letter `old` per route, then after 3.5 s one `new`; the run deletes exactly `old` on the three routes with retention and nothing on `rt-keep`; `omb_dead_letters_expired_total` counts 1; the audit log has `dead-letter.expire` by `system` for the three routes; a second run deletes nothing; the dead-letter page says "deleted 3s after" and shows "Expires". Mutation check: when the age is ignored, the test fails because `new` is deleted too.

### T-75 Service Bus configuration (unit test)
- Class: `config.ServiceBusConfigTest` (7 tests)
- Expected: a Service Bus connection has either a connection string (SAS) or a namespace (Entra ID), not both and not neither; a namespace must be a host name; the connection string never appears in `toString()`; an endpoint needs a connection and either a queue or a topic; a subscription only with a topic; `sessions` defaults to false; topic, subscription and sessions are refused on other endpoint types and `message-format` on Service Bus; a topic source needs a subscription, a target none; a Service Bus dead-letter endpoint must be a queue without sessions; routes must reference a defined connection (`omb.servicebus.<name>`).

### T-76 Service Bus source and target (unit test)
- Class: `bridge.ServiceBusEndpointTest` (4 tests)
- Expected: a queue source uses peek-lock, one message at a time, no prefetch, lock renewal for 7 days and the connection string; a topic source with sessions reads subscription `omb`, up to 8 sessions in parallel with one message each, and signs in with Entra ID (`AZURE_IDENTITY`, namespace) without connection string; a message gets the source id as `MessageId`, `text/plain` for text, the source id and dead-letter details as application properties, no other headers; a session target keeps the incoming session id, otherwise the route id; bytes are sent as `application/octet-stream`.

### T-77 Service Bus with the emulator
- Class: `bridge.ServiceBusBridgeIT` (7 tests), routes `sb-to-rabbit` (queue `sb.in` → RabbitMQ), `rabbit-to-sb` (RabbitMQ → queue `sb.out`), `topic-to-sessions` (`sb.topic`/`omb` → session queue `sb.session.out`), `sessions-to-rabbit` (session queue `sb.session.in` → RabbitMQ), `lock-to-rabbit` (`sb.lock` → RabbitMQ queue that is missing at first, retries every 1 to 2 s).
- Expected: 30 queue messages arrive in order and `sb.in` is empty afterwards (completed); 20 RabbitMQ messages arrive in order with the RabbitMQ message id as `MessageId` and application property; with duplicate detection on `sb.out`, a second send with the same source id is dropped; 10 topic messages arrive in order in session `topic-to-sessions`; two interleaved sessions (`a`, `b`) each arrive in order; while the route retries for 15 s (three lock durations), the lock is renewed: after the target queue appears both messages arrive once and in order, `sb.lock` is empty and its dead-letter queue too (one delivery allowed, so an expired lock would have dead-lettered the message); the connection test reports a readable queue, a writable topic, a readable session queue (the waiting message is only peeked and still there afterwards), a missing queue, a missing subscription and a namespace that does not answer (also for a session source, where "no session waiting" must not count as reachable).
- Mutation checks: without lock renewal (`maxAutoLockRenewDuration=0`) the lock test fails; without `MessageId` the message-id test and the duplicate-detection test fail; when any timeout counts as "no session waiting", the connection test fails (found in the live check, where an unreachable Entra ID namespace was reported as OK).

### T-78 Azure workload identity in the Helm chart (chart test)
- Script: `deploy/helm/omb/tests/test_chart.py`, test `test_azure_workload_identity_uses_the_given_service_account_and_pod_label`
- Expected: by default no service account is set; `serviceAccountName` and `podLabels` (e.g. `azure.workload.identity/use: "true"`) are put on the pod; selector labels stay unchanged. Failed before the chart change (`KeyError: 'serviceAccountName'`).

### T-79 Service Bus dead letters
- Class: `deadletter.ServiceBusDeadLetterIT` (4 tests), routes `to-sb-dlq` (RabbitMQ → missing queue, dead letters in Service Bus `sb.dlq`), `from-sb` (Service Bus `sb.dl.src` → missing queue, dead letters in RabbitMQ), `from-topic` (`sb.topic.dl`/`omb`, dead letters in `sb.dlq.topic` with `retention: 3s`), `from-session` (session queue `sb.session.dl`, dead letters in RabbitMQ); no retries.
- Expected: five failed messages are listed in order with id `ombDeadLetterId`, route, reason, text flag and parking time; listing removes nothing; deleting the third, the fourth and then the first (which the first delete set aside) leaves `dl-2`, `dl-5`; a deleted id is not found again; `sb.dlq` allows two deliveries and its own dead-letter queue stays empty, so passing messages did not use them up; a resent dead letter fails again and is parked again with a new id. A dead letter of a Service Bus source is resent to the queue and delivered once the target exists. Resending a dead letter of a topic source is refused and leaves it in place; it expires after 3 s. A dead letter from session `customer-42` carries `ombDeadLetterSessionId` and, resent while the route is stopped, is in session `customer-42` of the source queue.
- Mutation checks: abandoning instead of deferring passed messages makes the first test fail (Service Bus moved `dl-1` away after two deliveries); without mapping `ombDeadLetterSessionId` back on resend the session test fails.

### T-80 Local quick start logins
- Class: `dev.DevQuickstartIT` (11 tests), bridge started with `config/dev-local.yml` and `config/dev-oidc.yml` (issuer moved to the test Keycloak's random port), Keycloak 26.4 with the dev realm `dev/keycloak/omb-realm.json`.
- Expected: `ada`, `otto` and `vera` log in through the local form with their documented passwords and see the overview as admin, operator and viewer; a wrong password goes back to `/login?error`; the login page offers "Log in with Keycloak"; `kim`, `kate` and `vic` log in through Keycloak as admin, operator and viewer; `gus` logs in as operator through the group `/IT/omb-operators`; `nora` (no bridge role) and `pat` (only in `/Partners/omb-operators`) get 403.
- Mutation check: with `ada` changed to operator in `config/dev-local.yml` the local login test fails.

### T-81 Local quick start files fit together
- Class: `dev.DevSetupTest` (5 tests).
- Expected: the `keycloak` service of `docker-compose.yml` runs only with profile `keycloak`, imports `dev/keycloak/omb-realm.json` (which exists) with `start-dev --import-realm`, and listens on port 8180, which is the port of the issuer in `config/dev-oidc.yml`; the `rabbitmq` service mounts `dev/rabbitmq/`, whose definitions declare every RabbitMQ queue of `config/example-routes.yml` as durable and bring the `omb` user with full permissions on `/` (definitions loaded at boot replace the default user); `ibmmq` and `servicebus-sql` run with `platform: linux/amd64`, because their images have no arm64 variant and Docker on Apple silicon refuses them otherwise. The first two tests failed before the files existed, the platform test before `docker-compose.yml` set the platform. The shell blocks (` ```sh `) of the guides in `DocsStyleTest.STE_GUIDES` (before 0.3.7: `README.md` and `docs/start-dev.md`) contain no `#` comments, because zsh, the default shell on macOS, passes a pasted `# comment` to the command as arguments; this test failed on 15 commented lines before the guides were rewritten. `docs/start-dev.md` explains `Could not find a valid Docker environment` and shows the `DOCKER_HOST` export from the current Docker context, with which `mvn verify` passed on a MacBook Air (2026-12-10); this test failed before the guide had it.

### T-82 DPCU loopback test setup fits together
- Class: `dev.LoopbackSetupTest` (15 tests), reads `config/loopback-test.yml` with the configuration editor's codec and runs `dev/loopback-setup.sh --dry-run`.
- Expected: the configuration has exactly the six routes `DPCU1-smb-to-ibm` (`smb_to_DPCU1` → `ibm_to_DPCU1`), `DPCU1-ibm-to-smb` (`ibm_from_DPCU1` → `smb_from_DPCU1`), `DPCU2-smb-to-rabbit` (→ exchange `rabbit_to_DPCU2`), `DPCU2-rabbit-to-smb` (`rabbit_from_DPCU2` →), `DPCU3-smb-to-asb` (→ topic `asb_to_DPCU3`) and `DPCU3-asb-to-smb` (subscription `asb_from_DPCU3` →); each route has a dead-letter queue on the system of its pair (the two DPCU2 routes share `rabbit_dlq_DPCU2`, all others have their own) and 3 redeliveries, so failed messages reach it; each SMB endpoint uses its own SMB connection to the share of the same name on `localhost:1445`; the configuration passes the editor rules (so `PUT /api/config` accepts it). The dry run appends a share section for each of the six shares and reloads Samba, defines `ibm_to_DPCU1`, the alias `ibm_from_DPCU1` and both IBM MQ dead-letter queues with authority for `app`, declares the RabbitMQ queues, the fanout exchange and its binding; `dev/servicebus-emulator.json` defines the topic, the subscription and both Service Bus dead-letter queues. An unknown option exits with 2 and prints the usage. The script uses no bash feature that the bash 3.2 of macOS lacks (associative arrays, negative array indexes, case conversion, `mapfile`/`readarray`, `|&`, `&>>`) and no GNU `date +%N`. Started with `sh` (dash on Linux) it runs itself again with bash and prints the same dry run; a pasted `# comment` (`#` as first argument) exits with 2 and explains the zsh behaviour; the dry run waits for the RabbitMQ management API (`GET /api/overview`) before the first queue. Hints print the command to run on a line of its own and without quotes (a fake `docker` that reports no running service makes the script print `docker compose --profile servicebus up -d` alone on a line; the zsh comment hint prints `setopt interactivecomments` alone on a line), because a command copied together with its closing quote leaves zsh waiting at `quote>`.
- All tests failed before the files existed; the redelivery test failed while the routes used the default (retry forever, so the dead-letter queues would never be used); the IBM MQ test failed while the script granted authority to the group `mqclient`, which the developer image does not have; the bash 3.2 test failed on the negative array index, the associative array and `%N` that broke the script on a MacBook Air. The dead-letter test failed before pair DPCU2 was switched to the shared queue (2026-12-11).


### T-83 Named RabbitMQ and IBM MQ connections in the configuration (unit test)
- Class: `config.NamedConnectionConfigTest` (15 tests).
- Expected: a RabbitMQ connection needs `host` and `username` (port defaults to 5672, virtual host to `/`, port 1 to 65535), an IBM MQ connection needs `queue-manager`, `channel` and `conn-name`; neither prints its password. An endpoint without `connection` (or with `connection: default`) uses `default`; a route that names an undefined connection is refused with the path to define it, and a RabbitMQ connection does not count for an IBM MQ endpoint. The name `default` is reserved, names allow letters, digits, `-` and `_`. A configuration without named connections reads as before. YAML and JSON round-trip unchanged and leave out defaults; unknown connection settings and the deployment settings `omb.ibmmq.queue-manager` are reported with their path; seeding from a Spring file takes `omb.rabbitmq.connections` and `omb.ibmmq.connections` but not the default connection's settings. In database mode passwords must be `${VAR}` references to set variables, `${...}` is refused in all other connection settings, references are resolved for the running bridge and plain passwords are masked on export. The JSON schema accepts the example and the canonical output and refuses missing, unknown and invalid settings, invalid names and the deployment settings under `omb.ibmmq`; `config.ConfigSchemaTest` checks that `rabbitmqConnection` and `ibmmqConnection` list exactly the settings of the model.
- Written before the configuration model existed.

### T-84 Named connections in routes, route changes and the editor (unit tests and web UI)
- Classes: `bridge.NamedConnectionRoutesTest` (3 tests, no broker needed), `configstore.RouteChangesTest#aChangedRabbitMqOrIbmMqConnectionChangesOnlyTheRoutesThatUseIt`, `configstore.DraftEditorTest` (2 new tests), `configstore.ConfigEditorIT#namedRabbitMqAndIbmMqConnectionsCanBeEditedWithTheForms`.
- Expected: endpoints without connection keep the URIs `ibmmq:queue:...` and `spring-rabbitmq:default?...` and open no named connection; a named connection gets its own Camel component (`ibmmq-central-1`, `spring-rabbitmq-partner-2`), shared by all routes that use it, with a transacted JMS configuration over a cached connection factory, or a RabbitMQ factory with the configured host, port and virtual host and with publisher confirms and returns. Changed settings get a new component while the old one stays until `retain` is called with the new configuration; then the old one is removed, and with no route left all named components are removed. A changed RabbitMQ or IBM MQ connection changes only the routes that use it, and so does moving an endpoint to another connection. The editor adds, changes, renames and removes both kinds of connection, keeps the `connection` of RabbitMQ and IBM MQ endpoints (empty means default), refuses to remove a connection in use and the name `default`; the web page lists the default connections as read-only rows, shows the address of named ones, offers them in the route form, shows endpoints as `ibmmq:central:IN`, and validation refuses a plain password.
- Mutation check: when every IBM MQ endpoint is given the default component, two tests of `NamedConnectionRoutesTest` fail.

### T-85 Routes across two RabbitMQ brokers and two IBM MQ queue managers
- Class: `bridge.NamedConnectionsIT` (5 tests), file mode, routes `qm1-to-partner` (default QM1 `DEV.OMB.NC.IN` → RabbitMQ `partner` = second broker, `nc.out`), `partner-to-central` (second broker `nc.in` → IBM MQ `central` = QM2, `DEV.OMB.NC.OUT`) and `central-poison` (QM2 → `partner` queue `nc.late`, missing at first; 1 redelivery; dead letters to QM2 `DEV.OMB.NC.DLQ`). Passwords are `${...}` references.
- Expected: each message arrives on the broker or queue manager that the target names (the queues exist only there); the poison message is parked on QM2 with `ombDeadLetterSource` `ibmmq:central:DEV.OMB.NC.POISON`, listed through the named connection, resent through it once `nc.late` exists, and arrives there. The connection test passes for every endpoint (`DEV.OMB.NC.OUT` exists only on QM2) and, with a wrong password for `central`, fails for every `central` endpoint with MQ reason 2035, without opening a connection for the running routes. Readiness is UP and lists `rabbitConnections.partner` and `ibmmqConnections.central` as UP.

### T-86 Named connections changed at runtime (database mode)
- Class: `configstore.NamedConnectionsReloadIT` (4 tests, in order), route `reload` from RabbitMQ `partner` to IBM MQ `central` (QM2).
- Expected: a plain RabbitMQ password is refused and opens no connection; adding the route with `partner` on the first broker carries a message at once; moving `partner` to the second broker reports `changed: reload`, the message then comes from the second broker, a message on the first broker stays there, and only one RabbitMQ component for `partner` is left; removing the route closes both named connections and removes their components. Four versions are stored and the export keeps the password reference.
- Mutation check: without closing unused connections after applying (`MessagingConnections.retain`), the last two tests fail.

### T-87 TLS settings in the configuration (unit test)
- Class: `config.TlsConfigTest` (10 tests); `config.ConfigSchemaTest` checks that the schema definition `tls` lists exactly the settings of `TlsSettings`.
- Expected: a `tls` block switches TLS on (`enabled` and `verify-hostname` default to true); it needs exactly one of `ca` and `truststore`, `certificate` and `private-key` only together, and not together with `keystore`; with `enabled: false` nothing is checked. `cipher-suite` and `peer-name` are refused for RabbitMQ, IBM MQ with TLS needs a `cipher-suite`; connections without `tls` stay as they were. Neither the connection nor the TLS settings print passwords. YAML and JSON round-trip unchanged and leave out defaults; unknown TLS settings and invalid combinations are reported with their path. In database mode TLS passwords must be `${VAR}` references (`truststore-password`, `private-key-password`, `keystore-password`), files must exist, `${...}` is refused in paths; references are resolved for the running bridge and plain passwords are masked on export. The JSON schema accepts the example and the canonical output and refuses unknown settings and a non-boolean `verify-hostname`.
- Written before the model existed (did not compile).

### T-88 SSL contexts from PEM and PKCS12 files (unit test)
- Class: `tls.TlsContextsTest` (7 tests), with certificates generated by `support.TestCertificates` (Bouncy Castle, test scope only) and TLS handshakes against a local `SSLServerSocket`.
- Expected: the CA from a PEM file is trusted, a server certificate of another CA is refused; a server that requires a client certificate refuses a client without one and accepts the client certificate from PEM files, from a PKCS12 keystore (with a PKCS12 truststore) and with an encrypted PEM key and its password. The IBM MQ socket factory verifies the host name (also when layered over a plain socket, as the IBM MQ client does) unless `verify-hostname: false`. A missing file, a file without PEM certificate and a wrong store password give a message that names the setting and the file. The loaded CA and client certificates are listed for the expiry metric.
- Mutation check: without the host name verifying socket factory, `verifiesTheHostNameUnlessSwitchedOff` fails.

### T-89 Certificate expiry metric (unit test)
- Class: `tls.TlsCertificateMetricsTest` (4 tests).
- Expected: `omb_tls_certificate_expiry_seconds` with labels `system`, `connection` and `certificate` (`ca`, `client`) shows the seconds until the earliest certificate expires; an expired certificate is negative; without client certificate there is no `client` row; registering a connection again replaces its values, removing it removes them; connections without TLS or with `enabled: false` are not listed.

### T-90 RabbitMQ and IBM MQ connections over TLS
- Class: `tls.TlsConnectionsIT` (10 tests) against `support.TlsBrokers`: two RabbitMQ brokers with AMQPS only (client certificate optional / required) and IBM MQ queue manager QM3 with TLS on `DEV.APP.SVRCONN` and channel `OMB.MTLS.SVRCONN` with `SSLCAUTH(REQUIRED)`; server certificates name only `localhost`. Uses the factories of the bridge.
- Expected: RabbitMQ: a message round trip with the CA from PEM; without TLS no connection; mutual TLS refuses a client without certificate and works with PEM and with PKCS12 files; `127.0.0.1` is refused by host name verification and accepted with `verify-hostname: false`; a server of another CA is refused (`unable to find valid certification path`). IBM MQ: a round trip with the CA from PEM and cipher suite `TLS_AES_256_GCM_SHA384`; without TLS the channel refuses (reason 2397); the mutual TLS channel refuses a client without certificate and accepts the PKCS12 keystore; with a queue manager certificate for `mq.example` (switched with `ALTER QMGR CERTLABL`) host name verification refuses `localhost`, without verification it works; `peer-name: CN=localhost` works, `CN=qm.example` is refused (reason 2398); a server of another CA is refused.
- Found while writing: the RabbitMQ client switches host name verification on in `useSslProtocol(SSLContext)` and `setSslContextFactory`, so `verify-hostname: false` sets only the socket factory; the IBM MQ client resolves `127.0.0.1` back to `localhost` before the handshake, so the IBM MQ host name test uses a second certificate instead.

### T-91 The bridge with TLS everywhere
- Class: `tls.TlsBridgeIT` (3 tests): default RabbitMQ (`omb.rabbitmq.tls`) and default IBM MQ QM3 (`omb.ibmmq.tls`) over TLS, named RabbitMQ connection `partner` with mutual TLS from PEM files; routes QM3 → `partner` and default RabbitMQ → QM3.
- Expected: messages flow both ways; readiness is UP with `rabbit`, `jms` and `rabbitConnections.partner`; the connection test passes for all four endpoints; `/actuator/prometheus` lists `omb_tls_certificate_expiry_seconds` for `rabbitmq/default/ca`, `ibmmq/default/ca`, `rabbitmq/partner/ca` and `rabbitmq/partner/client`, and nothing else.

### T-92 Helm chart: TLS Secrets, default connections and expiry alert
- Class: `deploy/helm/omb/tests/test_chart.py` (4 new tests).
- Expected: without `tls.secrets` no TLS volume; each entry is mounted read-only at its `mountPath` with `defaultMode` 0440; an entry without `secretName` or `mountPath` is refused. `rabbitmq.tls` and `ibmmq.tls` become environment variables such as `OMB_RABBITMQ_TLS_PRIVATEKEY` (bound by Spring to `omb.rabbitmq.tls.private-key`). The PrometheusRule has `OmbTlsCertificateExpiresSoon` on `omb_tls_certificate_expiry_seconds < 14 days` (30 days with `certificateExpiryDays=30`).
- All 4 failed before the chart changes.

### T-93 Local TLS setup fits together
- Class: `dev.DevTlsSetupTest` (5 tests), runs `dev/tls/generate-certs.sh` into a temporary directory.
- Expected: the script creates the CA and server certificates for RabbitMQ and IBM MQ (names `localhost`, `127.0.0.1`, `rabbitmq-tls` / `ibmmq-tls`, IBM MQ subject `CN=ibmmq-tls`), a client certificate `CN=omb-bridge` and `client.p12`, all signed by the CA and readable by the bridge; a second run keeps the files, `--force` replaces them. The compose profile `tls` mounts the generated folders where the brokers read them (IBM MQ as amd64), the RabbitMQ configuration requires client certificates and defines `tls.in` and `tls.out`, `dev/tls/certs/` is ignored by git, and `config/dev-tls.yml` uses the generated files and passes the editor rules.

### T-94 Editor forms for TLS
- Classes: `configstore.DraftEditorTest.editsTheTlsSettingsOfRabbitMqAndIbmMqConnections`, `configstore.ConfigEditorIT.tlsOfRabbitMqAndIbmMqConnectionsCanBeEditedWithTheForms`.
- Expected: the form field `tls` chooses `off` (no `tls` block, even with filled fields), `on` or `kept` (the settings with `enabled: false`); the unticked checkbox writes `verify-hostname: false`, the ticked one writes nothing (default). Reading a connection back gives `tls` = `on`/`off`/`kept` and the checkbox state. IBM MQ cipher suite and peer name are written; TLS without cipher suite is refused with the model's message and the draft stays unchanged, the form keeps what was typed. The page has a TLS column: `mutual TLS, no host name check`, `TLS`, `off (settings kept)`, `off`; a new form has TLS off and the checkbox ticked; the RabbitMQ form has no cipher suite field.

### T-95 Readable TLS errors
- Class: `tls.TlsErrorsTest` (7 tests), real TLS handshakes against a local server socket with test certificates.
- Expected: an untrusted server certificate, an expired one, a host name not in the certificate, a server that requires a client certificate, and a server without TLS (answering like RabbitMQ with the AMQP header) each give their sentence; an unreadable `ca` keeps the message of PR #22 (`tls.ca: cannot read … (file not found)`); IBM MQ reasons 2397, 2398, 2393 and AMQ9503 are explained only for IBM MQ, other errors give nothing.
- Found while writing: a server that closes after 4 bytes makes the JDK report `Remote host terminated the handshake`; with the 8 bytes RabbitMQ really sends, it reports `Unsupported or unrecognized SSL message`. The first case gets a sentence of its own.

### T-96 Connection test with TLS errors
- Class: `tls.ConnectionTesterTlsIT` (10 tests) against `support.TlsBrokers` and the plain RabbitMQ of `TestInfrastructure`, named connections only.
- Expected: RabbitMQ over TLS passes (`queue … exists`); another CA, `127.0.0.1`, no client certificate on the mutual TLS broker, TLS against the plain port 5672 and a missing CA file each give the readable detail; IBM MQ over TLS passes, another CA gives the untrusted sentence, `peer-name: CN=qm.example` gives reason 2398, the mutual TLS channel without client certificate gives the AMQ9503 sentence.
- Found while writing: the IBM MQ client reports a channel that requires a client certificate as reason 2059 with AMQ9503, not as 2397.

### T-97 Which routes share a dead-letter queue (unit test)
- Class: `config.DeadLetterSharingTest` (5 tests).
- Expected: routes share a dead-letter queue when type, connection and queue are equal; an endpoint without `connection` and one with `connection: default` are the same connection; the same queue name on another connection or system, or another case for RabbitMQ, is not shared; a route without dead-letter endpoint or an unknown route is not shared. Two routes with the same SMB dead-letter directory (`errors` and `/Errors/`) are refused with both route ids; separate SMB directories and shared queues are accepted.
- Failed against an empty `DeadLetterSharing` that reported nothing as shared (2 failures, 1 error from a test helper that built a route without dead letter but with finite retries; the helper was fixed).

### T-98 Routes sharing a RabbitMQ dead-letter queue
- Class: `deadletter.SharedDeadLetterIT#routesSharingARabbitMqQueueOnlyTouchTheirOwnDeadLetters`; routes `sh-rabbit-a` and `sh-rabbit-b` with missing targets park dead letters in `omb.sh.dlq`, `sh-rabbit-b` with `retention: 1s`.
- Set-up: a message without headers and one whose `ombDeadLetterRoute` names a removed route are put into the queue first, then `b1`, `a1`, `b2` are parked.
- Expected: `a` lists only `a1`, `b` only `b1`, `b2` (in order; `list(b, 1)` gives `b1`); `a` is shared with `b`; 2 unassigned messages. Resending or deleting `b`'s dead letters or the removed route's message through `a` gives "not found" and leaves them in place. `a1` is resent to `a`'s target. The retention job deletes `b`'s two dead letters only; the two unassigned messages are still in the queue, in order.
- Before the implementation: `b`'s list held the foreign messages, so the test timed out waiting for exactly `b`'s dead letters.

### T-99 Routes sharing an IBM MQ dead-letter queue, and the dead-letter page
- Class: `deadletter.SharedDeadLetterIT#routesSharingAnIbmMqQueueOnlyTouchTheirOwnDeadLettersAndThePageSaysSo`; routes `sh-mq-a` and `sh-mq-b` share `DEV.OMB.SH.DLQ`.
- Expected: each route lists only its own dead letter (message selector on `ombDeadLetterRoute`); a plain MQSTR message put by hand counts as 1 unassigned. The dead-letter page of `sh-mq-a` (operator) shows `a`'s message, "Shared with route `sh-mq-b`" and "1 message in this queue belongs to none of these routes", not `b`'s message. Deleting `b`'s dead letter through `a` in the web UI leaves it in place; `b`'s is resent to its target, `a`'s deleted; expiry for `a` deletes nothing else; the message put by hand is still in the queue.
- Before the implementation: the test timed out, because both routes listed all three messages.

### T-100 A route with its own dead-letter queue is unchanged
- Class: `deadletter.SharedDeadLetterIT#aRouteWithItsOwnQueueStillListsMessagesWithoutRoute`; route `sh-own` with `omb.sh.own.dlq`.
- Expected: a message without `ombDeadLetterRoute` is listed as before; not shared, 0 unassigned; the page has no sharing note.

### T-101 Routes sharing a Service Bus dead-letter queue
- Class: `deadletter.SharedServiceBusDeadLetterIT`, emulator queue `sb.dlq.shared` (added to `src/test/resources/servicebus/emulator-config.json`); routes `sb-shared-a` and `sb-shared-b`.
- Expected: after a message without route and the dead letters `b1`, `a1`, `b2`, `a2` (in this order), each route lists only its own two, 1 unassigned; deleting `b1` through `a` gives "not found". Deleting `a2` passes and defers the other messages; `b` still lists `b1`, `b2`, resends `b2` (taken by its sequence number) to its target and deletes `b1`; `a` deletes `a1`; both lists are empty, the unassigned message stays.
- No clean red result: in the run before the implementation this class failed for an unrelated reason (the store classes were recompiled while it ran). The RabbitMQ and IBM MQ classes above show the missing filter.

### T-102 Which failures are message errors (unit test)
- Class: `bridge.MessageErrorsTest` (8 tests).
- Expected: `MessageErrorException` (filter, transform, SMB file name), also wrapped several levels deep, counts; so do Camel type-conversion failures and character-coding errors; IBM MQ reasons 2030 and 2031 as `MQException` linked to a `JMSException` and as text (`MQRC_MSG_TOO_BIG_FOR_Q`); the RabbitMQ text `larger than configured max size` (the wording of `rabbit_channel.erl`); Service Bus `LINK_PAYLOAD_SIZE_EXCEEDED`. Not message errors: IBM MQ 2035 (not authorised) and 2009 (connection broken), RabbitMQ unroutable and confirm timeout, Service Bus timeout, connection refused, other exceptions, `null`. Own classes count with subclasses and when wrapped, in addition to the built-in ones; a cause cycle ends.
- 6 of 8 tests failed against a classifier that recognised nothing; the outage and cause-cycle tests expect "no" and passed.

### T-103 Own message-error classes in the configuration and the editor (unit tests)
- Classes: `config.MessageErrorConfigTest` (4 tests), `configstore.DraftEditorTest#ownMessageErrorClassesSurviveTheRouteForm`, `bridge.SmbFileNameValidationTest` (now expects `MessageErrorException`).
- Expected: `redelivery.dead-letter-immediately-on` is read from YAML, written back and read again unchanged (YAML and JSON); without it nothing is written and the 3-argument policy equals the 4-argument one with an empty list; an unknown class, a class that is not a `Throwable` and an empty name are refused with the setting's name, also as a codec error; the JSON schema accepts the list and refuses a plain string. The route form shows the list comma-separated and saves it back as a list.
- The configuration tests failed before the setting existed; the form test failed with `expected a list` until the form turned the field into a list.

### T-104 A failing transform is parked at once
- Class: `bridge.MessageErrorIT#aFailingTransformParksTheOriginalMessageAtOnceAndTheNextOneGetsThrough` and `#theDeadLetterPageShowsTheKind`; route `me-transform` with `transform: ${body.substring(5)}`, retrying forever, with a dead-letter queue.
- Expected: `abc` is parked unchanged with `ombDeadLetterAttempts: 1`, `ombDeadLetterKind: message-error` and a reason naming the transform, and `1234567` arrives as `67` within 10 s; the dead-letter page shows *Message error, not retried*.
- Before the change the route retried `abc` forever, so `1234567` never arrived.

### T-105 A file name SMB refuses is parked at once
- Class: `bridge.MessageErrorIT#aFileNameSmbRefusesIsParkedWithoutWaitingForRetries`; route `me-smb` with `file-name: $simple{header.name}`, 5 retries from 10 s.
- Expected: `bad:name.txt` is parked after one attempt, `good-name.txt` is written, all within 10 s (the first retry alone would wait 10 s).

### T-106 A message too large for the IBM MQ queue is parked at once
- Class: `bridge.MessageErrorIT#aMessageTooLargeForTheIbmMqQueueIsParkedAtOnce`; queue `DEV.OMB.ME.SMALL` with `MAXMSGL(1000)` (defined with `TestInfrastructure.runMqsc`), 5 retries from 10 s.
- Expected: the 2000-byte message is parked after one attempt with reason 2030; `small` arrives within 8 s.

### T-107 Own error classes, outages and routes without dead-letter queue
- Class: `bridge.MessageErrorIT#ownErrorClassesAreParkedAtOnceAndOtherFailuresStillRetried` and `#withoutDeadLetterQueueAMessageErrorIsRetriedAndTheLogSaysSo`.
- Expected: with `dead-letter-immediately-on: [...ReliableRabbitSender$RabbitDeliveryException]` a message to a missing queue is parked after 1 attempt (`message-error`) within 10 s; the same failure on a route without that setting is retried (3 attempts, `retries-exhausted`). A route without dead-letter queue keeps the failing message in flight, retries it, and logs once "the message itself causes this failure, so retrying will not help; give the route a dead-letter endpoint".

### T-108 A message too large for Service Bus is parked at once
- Class: `bridge.MessageErrorServiceBusIT`, emulator queue `sb.me.out` (added to `src/test/resources/servicebus/emulator-config.json`), 5 retries from 10 s.
- Expected: a 400 KB message is parked after one attempt (`message-error`) and `small` arrives in `sb.me.out`.
- Before the change the large message was retried with 10 s delays, so nothing was parked within 8 s.

### T-109 Without branding settings the UI keeps its name
- Class: `ui.branding.BrandingTest#withoutSettingsTheUiKeepsItsNameAndColorsAndOnlyTheFooterShowsTheVersion`.
- Expected: title "Open Message Bridge", no logo, default favicon `/favicon.svg`, mode `auto`, no environment badge, footer text, links, "powered by" or welcome text; the footer shows the version; the theme style sheet sets no colors or fonts; no warnings.

### T-110 Colors become CSS variables; dark mode follows the system
- Class: `ui.branding.BrandingTest#colorsBecomeCssVariablesWithAReadableTextColorAndDarkOverrides`.
- Expected: `--primary`, `--nav-bg`, `--bg` carry the configured colors (lower case); button and navigation text become white on dark and black on light colors; the dark block (for `prefers-color-scheme: dark` unless `data-theme=light`, and for `data-theme=dark`) carries `colors-dark.primary` and keeps the light navigation colors but not the light page background; without `colors-dark` the light primary carries over; mode `DARK` becomes `dark`, mode `night` is refused naming `omb.branding.mode`.

### T-111 Invalid colors, texts and links stop the start
- Class: `ui.branding.BrandingTest#invalidColorsTextsAndLinksAreRefused`.
- Expected: refused with the setting named: a color that is not `#rrggbb` (also an attempt to inject CSS), a title over 80 characters, a font family with quotes or braces, a `javascript:` link, 4 footer links, an environment label over 16 characters and an invalid badge color.

### T-112 Footer, login text, environment badge and "powered by"
- Class: `ui.branding.BrandingTest#footerLoginTextEnvironmentBadgeAndPoweredBy`.
- Expected: footer text, links (https and mailto), no version with `show-version: false`, "powered by" on; welcome text keeps its line break; tab title `[PROD] Overview · Open Message Bridge`; badge color with white text; without a color the badge is gray.

### T-113 Files are read from the assets folder and get versioned URLs
- Class: `ui.branding.BrandingTest#filesAreReadFromTheAssetsFolderAndServedUnderVersionedUrls`.
- Expected: logo, favicon and custom CSS URLs are `/branding/assets/<file>?v=<12 hex digits>`; content types `image/svg+xml`, `image/png`, `font/woff2`, `text/css;charset=UTF-8`; other files in the folder and `../` names are not served; `@font-face` rules for weights 400 and 700 and `--font:"Inter", system-ui, ...`; a changed logo gets a new URL.

### T-114 Bad files are refused; poor contrast is reported
- Class: `ui.branding.BrandingTest#badFilesAreRefusedAndPoorContrastIsReported` and `#contrastRatioMatchesWcag`.
- Expected: refused with the setting named: files without `assets-dir`, a missing folder, a missing file, `../logo.svg`, a `.txt` logo, an `.svg` as custom CSS, a 600 KB logo (limit 512 KB), an `.svg` as font. Gray on gray navigation and a dark page background start but are reported with "4.5", once and not again under `colors-dark`. Contrast 21:1 for black on white and 4.48:1 for `#777777` on white.

### T-115 Login page and pages after login carry the branding
- Class: `ui.branding.BrandingIT#loginPageAndPagesAfterLoginShowTheCustomerBranding`; full branding with a temporary assets folder, mode `dark`.
- Expected: login page with tab title `[PROD] Log in · ACME Message Hub`, `<html lang="en" data-theme="dark">`, favicon, theme and custom style sheet links, logo, title, badge and the welcome text escaped (`<b>` shown as text); the overview shows only the logo in the navigation bar (title hidden next to it), the badge and the footer with the escaped link and "Powered by Open Message Bridge"; `/branding/theme.css` holds the colors and the font.

### T-116 Only configured files are served, also before login
- Class: `ui.branding.BrandingIT#onlyConfiguredFilesAreServedAndSvgCannotRunScripts`.
- Expected: without login the SVG logo is served with `image/svg+xml`, `nosniff`, `Content-Security-Policy: default-src 'none'; style-src 'unsafe-inline'; img-src data:; sandbox` and one day of caching; PNG, WOFF2 and CSS with their types; a file in the folder that is not configured gives 404, an encoded `../` name a 4xx.

### T-117 Without branding the UI keeps its name and shows the version
- Class: `ui.WebUiIT#withoutBrandingTheUiKeepsItsNameAndShowsTheVersionInTheFooter`.
- Expected: login page with `Log in · Open Message Bridge`, `<html lang="en">` without `data-theme`, heading "Open Message Bridge", favicon `/favicon.svg`, no logo or badge; overview with the name in the navigation bar and a footer "Version <version> (<short commit>)" with the version from `build-info.properties` and the commit from `git.properties`, no "Powered by"; `/favicon.svg` and `/branding/theme.css` are served; `/actuator/info` shows `build.version` and `git.commit.id` (the short commit).
- Failed on `main` before the change (no favicon, no footer). The commit was added with the release process: the test did not start before (no `GitProperties` bean).

### T-119 An optional logo in the footer
- Class: `ui.branding.BrandingTest#theFooterCanShowALogoWithAltTextAndLink` and, in the page, `ui.branding.BrandingIT#loginPageAndPagesAfterLoginShowTheCustomerBranding`.
- Expected: `footer.logo` gets a versioned URL and is served; alt text and link are kept; without a logo nothing is shown. Refused with the setting named: a footer logo without `assets-dir`, without `logo-alt`, as a `.css` file, or with an `ftp://` link. In the page the logo follows the footer text as `<a class="footer-logo" href="https://group.example" rel="noopener"><img ... alt="Member of the Example Group" title="Member of the Example Group"></a>`.
- Did not compile before the implementation.

### T-120 Optional dark-mode logos for the navigation bar and the footer
- Class: `ui.branding.BrandingTest#darkModeLogosAreUsedInDarkModeAndFallBackToTheLightLogos`, `ui.branding.BrandingDarkLogoIT#inModeAutoTheBrowserPicksTheDarkLogosWhenTheSystemIsDark` and, for mode `dark`, `ui.branding.BrandingIT#loginPageAndPagesAfterLoginShowTheCustomerBranding`.
- Expected: `logo-dark` and `footer.logo-dark` get versioned URLs and are served (SVG and PNG). Mode `auto`: the light logo is the image and the dark one a `<picture>` source with `media="(prefers-color-scheme: dark)"`, on the login page, in the navigation bar and in the footer (alt text and tooltip kept). Mode `dark`: the dark logo is the image, no `<picture>`; a footer logo without `logo-dark` stays the light one. Mode `light`: the dark logos are never used. Without dark logos the light logos are shown in every mode. Refused with the setting named: a dark logo without its light logo, without `assets-dir`, as a `.css` file, or a missing file.
- Did not compile before the implementation.

### T-121 The environment badge can have its own color in dark mode
- Class: `ui.branding.BrandingTest#theEnvironmentBadgeCanHaveItsOwnColorInDarkMode`.
- Expected: `environment.color-dark` goes with a readable text color (black on `#ffb4ab`) into the dark block (system setting and `data-theme=dark`), while `environment.color` stays in `:root`; without `color-dark` no dark block is written, so the light badge color carries over; `color-dark` alone keeps the gray badge in light mode; `red` is refused naming `omb.branding.environment.color-dark`.
- Did not compile before the implementation.

### T-118 Helm chart: branding settings and files
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_branding_settings_become_omb_branding_and_files_come_from_a_configmap`.
- Expected: by default no `branding.yml` and no `branding` volume; with `branding.settings` and `branding.existingConfigMap` the ConfigMap holds `branding.yml` with `omb.branding` and `assets-dir: /branding`, `SPRING_CONFIG_ADDITIONAL_LOCATION` loads it, and the given ConfigMap is mounted read-only at `/branding`.
- Failed before the chart change.

### T-124 Several claims and several roles or groups per bridge role
- Class: `ui.OidcRoleMapperTest#readsSeveralClaimsAndSeveralGroupsPerRole`.
- Expected: with `roles-claims: [roles, groups]` a viewer value in `roles` and an operator group in `groups` give both roles; a distinguished name with commas is matched as one value; two configured values give admin and viewer; configured lists replace the default names (`omb-viewer`, `omb-operator`, `omb-admin` give nothing); no case folding or partial matches; the single settings and the lists are combined, a claim named twice is read once.
- Did not compile before the implementation.

### T-125 Keycloak group paths are matched safely
- Class: `ui.OidcRoleMapperTest#matchesKeycloakGroupPathsSafely`.
- Expected: the configured name `omb-viewers` matches the top-level path `/omb-viewers`; `/IT/omb-operators` matches only its full path, not `omb-operators`; `/Partners/omb-admins` does not match `omb-admins`, `/IT/omb-viewers` does not match `omb-viewers`.

### T-126 The Entra ID groups overage is recognized
- Class: `ui.OidcRoleMapperTest#recognizesTheEntraIdGroupsOverage`.
- Expected: `_claim_names` with `groups` is an overage when the `groups` claim is read (the bridge logs a warning); a normal `groups` claim, a malformed `_claim_names` and a configuration that does not read groups are not.

### T-127 Helm chart: several claims and groups per role
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_web_ui_oidc_reads_several_claims_and_groups_per_role`.
- Expected: by default `OMB_UI_OIDC_ROLES_CLAIM` is `roles`, the single role variables are empty (the bridge's defaults apply) and no list variables are set. `rolesClaims`, `adminRoles`, `operatorRoles` and `viewerRoles` become indexed variables such as `OMB_UI_OIDC_ADMINROLES_0_`, so a distinguished name with commas stays one value.
- Failed before the chart change.

### T-128 Login through a Keycloak group
- Class: `ui.OidcLoginIT#userInAConfiguredGroupCanOperate` and `#userInAGroupOfTheSameNameElsewhereIsRefused`; test realm with a "Group Membership" mapper (claim `groups`, full path), bridge with `roles-claims: [roles, groups]` and `operator-roles: [omb-operator, /IT/omb-operators]`.
- Expected: `gus`, who has no realm role but is in `/IT/omb-operators`, sees the overview as operator with *Stop*; `pat`, only in `/Partners/omb-operators`, gets 403. `kate` (realm role) still logs in as operator.
### T-133 Dead-letter content is shown as text or hex
- Class: `deadletter.DeadLetterContentTest` (2 tests).
- Expected: UTF-8 text with umlauts, tabs and line breaks and an empty body are printable; a PDF (marked as text by the SMB store), a NUL byte, invalid UTF-8 and an escape character are not. The hex dump has offset, 16 bytes in two groups of 8 and the ASCII column, and the last line is padded. Pages show at most 64 KB of text (never half a multi-byte character) and 4 KB as hex and say so. Download names: the original SMB file name with unsafe characters and leading dots replaced (`..\x"y.pdf` becomes `___x_y.pdf`), an id with an extension as it is, otherwise the id with `.txt` or `.bin`.
- Did not compile before the implementation.

### T-134 Hex view and download on the dead-letter page
- Class: `deadletter.DeadLetterContentIT` (2 tests); route with an SMB dead-letter directory holding a 14-byte PDF and a JSON file.
- Expected: the page shows "Binary content (14 bytes), shown as hex" with the hex line and `|%PDF-1.7......|`, the JSON as escaped text, and a download link for each. An operator's download returns exactly the PDF bytes as `application/octet-stream`, `attachment; filename="invoice-7.pdf"`, `nosniff` and `no-store`, and is audited as `dead-letter.download` with user, route and id; a viewer gets 403, an unknown id 404, an encoded `../` id 4xx.

### T-135 Endpoints on a switched-off default connection are refused
- Class: `config.ConfigRulesTest#endpointsOnASwitchedOffDefaultConnectionAreRefused`.
- Expected: with both default connections on, a configuration with an SMB-only route, a route on the default RabbitMQ connection and a route from a named RabbitMQ connection to the default IBM MQ connection passes. With `omb.rabbitmq.enabled=false` and `omb.ibmmq.enabled=false`, `check` and `checkDefaultConnections` report exactly `omb.routes[1].source` (default RabbitMQ) and `omb.routes[2].target` (default IBM MQ), each naming the setting and where to define a named connection; SMB endpoints and the named connection pass. With IBM MQ switched on again only the RabbitMQ error remains. Without the settings both default connections are on.
- Did not compile before the implementation.

### T-136 An SMB-only bridge is ready and moves files without brokers
- Class: `bridge.SmbOnlyIT#anSmbOnlyBridgeIsReadyAndMovesFilesWithoutBrokers`; PostgreSQL and Samba only, both default connections switched off and pointed at a closed port.
- Expected: `/actuator/health/readiness` answers 200 `UP` with `db` and without `rabbit` or `jms`; no `ibmMqConnectionFactory` bean; a file in `smbonly-in` arrives unchanged in `smbonly-out`; the editor lists both default connections as `switched off (omb.<system>.enabled=false)`.
- Failed before the implementation: the start stopped with "Health contributor 'jms' defined in 'management.endpoint.health.group.readiness.include' does not exist" (checked again by restoring the old `application.yml`).

### T-137 A route on a switched-off default connection stops the start
- Class: `bridge.SmbOnlyIT#aRouteOnASwitchedOffDefaultConnectionStopsTheStart`.
- Expected: a bridge started from configuration files with a RabbitMQ to IBM MQ route on the default connections and both switched off does not start; the cause names `omb.routes[0].source` (RabbitMQ) and `omb.routes[0].target` (IBM MQ).

### T-138 Helm chart: default connections can be switched off
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_default_rabbitmq_and_ibmmq_connections_can_be_switched_off`.
- Expected: by default `OMB_RABBITMQ_ENABLED` and `OMB_IBMMQ_ENABLED` are `true` and the host, queue manager and password variables are set. With `rabbitmq.enabled=false` and `ibmmq.enabled=false` both are `false`, and none of `RABBITMQ_HOST`, `RABBITMQ_PORT`, `RABBITMQ_USER`, `RABBITMQ_PASSWORD`, `OMB_RABBITMQ_TLS_*`, `IBMMQ_QMGR`, `IBMMQ_CHANNEL`, `IBMMQ_CONN_NAME`, `IBMMQ_USER`, `IBMMQ_PASSWORD`, `OMB_IBMMQ_TLS_*` is set; `OMB_DB_PASSWORD` stays.
### T-170 Helm chart: built-in PostgreSQL with CloudNativePG
- Script: `deploy/helm/omb/tests/test_postgresql.py` (14 tests), run with the other chart tests (`python3 -m unittest discover -s deploy/helm/omb/tests`, needs `helm`). Renders with `--api-versions postgresql.cnpg.io/v1/Cluster` (and `barmancloud.cnpg.io/v1/ObjectStore` for backups) as if the operator were installed.
- Expected: off by default, no `Cluster`, `ScheduledBackup` or `PodMonitor`, and `OMB_DB_URL`, `OMB_DB_USER`, `OMB_DB_PASSWORD` come from `database.*` and the Secret as before. With `postgresql.enabled=true`: a `Cluster` `omb-db` (1 instance, `initdb` database and owner `omb`, 5Gi, operator's default image) annotated `helm.sh/resource-policy: keep` (not with `keepOnUninstall=false`); instances, image, storage size and class, resources and `postgresql.conf` parameters come from the values; with more than one instance `synchronous` is `{method: any, number: 1, dataDurability: required}` (`preferred` and off configurable, never with 1 instance); the bridge uses `jdbc:postgresql://omb-db-rw:5432/omb?sslmode=verify-full&sslrootcert=/etc/omb/postgresql/ca.crt` (also when `database.url` is set), user and password from Secret `omb-db-app`, and only `ca.crt` of Secret `omb-db-ca` mounted read-only at `/etc/omb/postgresql` (mode 0440); the created Secret has no `OMB_DB_PASSWORD`. Refused: no operator ("postgresql.enabled needs the CloudNativePG operator"), `instances=0`, backup without the Barman Cloud plugin, and a recovery whose backup would write into the archive it restores from (same object store and server name). `backup.objectStore` adds the Barman Cloud plugin as WAL archiver (server name = cluster name) and a `ScheduledBackup` (`0 0 2 * * *`, `immediate`, method `plugin`); `recovery.objectStore` bootstraps with `recovery` from external cluster `backup` and recreates database and owner `omb`; `podMonitor.enabled` adds a `PodMonitor` on port `metrics` of the instances.
- First run before the implementation: 12 of 13 failed (only "off by default" passed); the synchronous replication test was added after the live run below showed the operator's warning, and failed before its implementation.

### T-171 to T-175 Built-in PostgreSQL end-to-end in kind
- Script: `e2e/kind-e2e-postgresql.sh` (same kind cluster and infrastructure as T-26, without the external PostgreSQL; installs the CloudNativePG operator chart, then the bridge chart with `e2e/values-e2e.yaml` and `postgresql.enabled=true`).
- T-171: the chart creates the database, the bridge pod becomes ready, and every database connection of user `omb` uses TLS (`pg_stat_ssl`); the bridge's Secret has no `OMB_DB_PASSWORD`.
- T-172: a RabbitMQ message with id `pg-1` becomes file `inbox/e2e-pg-1.txt`; its id is stored in `CAMEL_MESSAGEPROCESSED` of `omb-db`; the same id sent again is consumed but not written.
- T-173: `helm uninstall` keeps the `Cluster`; after a new install the stored ids are still there and `pg-1` is still dropped as a duplicate.
- T-174: with `postgresql.instances=3`, a standby is synchronous (`pg_stat_replication.sync_state` `quorum`); the primary pod is deleted while 20 messages are published; another instance becomes primary, all 20 files are written, `e2e.in` ends empty and the bridge is ready again.
- T-175: the rendered chart with 3 instances is accepted by the API server with the operator's CRDs (`kubectl apply --dry-run=server`).
- Run in the cloud build environment with operator 1.31.0 built from source and `PG_IMAGE=omb-e2e/postgresql:18.7` (`e2e/postgresql/Dockerfile`: the official image with the postgres user moved to UID 26), because images on ghcr.io could not be downloaded there. First run: the official `postgres` image failed in `initdb` ("could not look up effective user ID 26"), hence that image.
- Observed in T-174 (not caused by this change, same with an external database that fails over): the id of `failover-1` was not stored. Its file had been written and the RabbitMQ message acknowledged when the primary was terminated, so the bridge log shows `FATAL: terminating connection due to administrator command` from the idempotent repository's `add`. The message is neither lost nor delivered twice, but a later message with the same id would not be recognised as a duplicate.
- Screenshots in the project files under `omb/built-in-postgresql/`.
- Not run live: backups and recovery with the Barman Cloud plugin (its image and an S3 store were not reachable); they are covered by the render tests of T-170 only.

### T-176 The image's Java runtime has every module the jar needs
- Class: `dev.ImageJavaModulesIT` (integration test: runs after `mvn package`, on the packaged jar).
- Steps: unpack `target/omb-<version>.jar`, run `jdeps --ignore-missing-deps --print-module-deps --multi-release 21 --recursive` of the JDK running the tests over `BOOT-INF/classes` with `BOOT-INF/lib/*`, read `ARG JAVA_MODULES` from the `Dockerfile`.
- Expected: every module jdeps names is in the list (today `java.base`, `java.compiler`, `java.desktop`, `java.instrument`, `java.net.http`, `java.prefs`, `java.rmi`, `java.scripting`, `java.security.jgss`, `java.security.sasl`, `java.sql.rowset`, `java.xml.crypto`, `jdk.httpserver`, `jdk.jfr`, `jdk.management`, `jdk.unsupported`), and so are the modules loaded only at runtime: `jdk.charsets` (IBM MQ code pages), `jdk.crypto.ec` (elliptic-curve TLS), `jdk.localedata`, `jdk.naming.dns`, `jdk.security.auth`, `jdk.security.jgss`, `jdk.zipfs`.
- First run before the implementation: failed ("Dockerfile has ARG JAVA_MODULES").

### T-177 Helm chart: OpenShift's restricted-v2 security context constraint
- Script: `deploy/helm/omb/tests/test_openshift.py` (5 tests), run with the other chart tests.
- Expected: by default the pod runs as `65532:65532` with fsGroup `65532`, `runAsNonRoot` and seccomp `RuntimeDefault`; with the API `security.openshift.io/v1` present (`--api-versions`) or `openshift=true` the pod security context holds only `runAsNonRoot` and seccomp, so OpenShift assigns user, group and fsGroup; `openshift=false` keeps the ids even on OpenShift; the container keeps no privilege escalation, a read-only root filesystem and all capabilities dropped; an own `podSecurityContext.runAsUser` is kept.
- First run before the implementation: 3 of 5 failed (the ids were 10001 and never left out).

### T-178 The health probe for container health checks
- Class: `tools.HealthProbeTest` (5 tests), against a local `com.sun.net.httpserver.HttpServer`.
- Expected: HTTP 200 gives exit code 0; 503 gives 1 with the status on stderr; an unreachable port gives 1; an endpoint that answers after 10 s gives 1 within 3 s (timeout 1 s); without argument the probe checks `http://127.0.0.1:8081/actuator/health/liveness`, with an argument that URI.
- Did not compile before the implementation.

### T-179 Ansible role omb_rhel: Quadlet units and lint
- Script: `deploy/ansible/tests/test_omb_rhel.py` (11 tests), renders the role's templates with Jinja2 and the role's defaults; `python3 -m unittest discover -s deploy/ansible/tests`.
- Expected: the collection version (`galaxy.yml`) and `omb_version` equal the version in `pom.xml`; `omb.container` runs the pinned image with `ReadOnly=true`, `DropCapability=ALL`, `NoNewPrivileges=true`, the configuration mounted `:ro,Z`, the management port published on `127.0.0.1` only; passwords appear only as `Secret=omb-<name>,type=env,target=<NAME>` lines, never as values; the health check is the probe of T-178 in exec form (`HealthCmd=["java",...]`, the image has no `/bin/sh`) with `HealthOnFailure=kill`, `Notify=healthy` and `AutoUpdate=registry`; with `omb_database: container` the bridge requires `omb-postgres.service` and points to `omb-postgres:5432`, the database is not published, runs read-only and has a `pg_isready` health check; the backup timer runs daily with `Persistent=true` and the service deletes dumps older than `omb_postgres_backup_days`; `omb_auto_update: false` leaves out `AutoUpdate`; `ansible-lint` with the production profile passes (skipped when not installed).
- First run before the implementation: all failed (no role). The exec form was added after the live test (T-180) showed the plain string failing.

### T-180 to T-186 RHEL 9 with Podman Quadlet, end to end
- Script: `e2e/rhel-quadlet-e2e.sh`. Target host: a systemd container with Podman 5.4 (`e2e/rhel/Dockerfile`, Ubuntu 25.10, because RHEL packages need a subscription), the images loaded into its Podman, a RabbitMQ test broker as a Quadlet unit of its own; the role is applied with `omb_database: container`, a RabbitMQ route `rhel.in` -> `rhel.out` with an upper-case transform and `RABBITMQ_PASSWORD` as Podman secret.
- T-180: the playbook passes; `omb-postgres.service` and `omb.service` are active, the bridge is `healthy` and its readiness is `UP`.
- T-181: a second run reports `changed=0`.
- T-182: a message `hello from quadlet` with id `rhel-1` arrives in `rhel.out` as `HELLO FROM QUADLET`; the id is stored in `camel_messageprocessed` of `omb-postgres`.
- T-183: the bridge runs as user 65532, read-only, without capabilities and with no-new-privileges; port 8081 is bound to `127.0.0.1`; neither password is in the role's unit files, `/etc/omb` or `podman inspect`; the image has no shell.
- T-184: after `systemctl restart omb` the same id `rhel-1` is dropped as a duplicate; `omb-postgres-backup.service` writes `/var/lib/omb/backup/omb-<time>.dump`; the backup timer and `podman-auto-update.timer` are enabled; the container carries `io.containers.autoupdate=registry`.
- T-185: the JVM is frozen with SIGSTOP; the health check times out, Podman kills the container and systemd restarts it (`NRestarts` rises), and it becomes healthy again.
- T-186: with a local registry as image source the bridge runs and is healthy; a broken image (the JVM prints its version and exits) is pushed under the same tag; `podman auto-update` reports `rolled back`, and the bridge runs the previous image and is active.
- Not covered (RHEL-specific): SELinux in enforcing mode, `dnf` and firewalld; see the manual checks.

### T-187 The Ansible collection carries the project's version
- Class: `dev.ReleaseScriptTest#theAnsibleCollectionCarriesTheSameVersion`, on a small project as T-139.
- Expected: with `deploy/ansible/galaxy.yml` version and `omb_version` of the role `omb_rhel` equal to the pom version, `check` passes; a different galaxy version fails naming `deploy/ansible/galaxy.yml`, a different `omb_version` fails naming `roles/omb_rhel/defaults/main.yml`, and `pr-check` fails too; a second role (`omb_kubernetes`) with a different `omb_version` fails naming its file; projects without a collection are not checked (T-139 to T-142).
- First run before the implementation: failed (`check` passed with differing versions).

### T-188 The project and every distributed form are Apache 2.0
- Class: `dev.LicenseFilesTest`.
- Expected: `LICENSE` holds the full Apache License 2.0 text (terms, end of terms, appendix), `NOTICE` names Open Message Bridge with its copyright; the `Dockerfile` copies both to `/licenses/` and sets the label `org.opencontainers.image.licenses="Apache-2.0"`, `.dockerignore` lets both files into the build context, the release workflow sets the same label; `galaxy.yml` says `license: [Apache-2.0]` and the collection carries an identical copy of `LICENSE`; `Chart.yaml` has `artifacthub.io/license: Apache-2.0`; the pom names `Apache-2.0`.
- First run before the implementation: failed (no `LICENSE`). The live image build then failed because `.dockerignore` kept `LICENSE` out of the build context; the test checks that too now.

### T-189 A folder in place of a configuration file stops the start
- Class: `config.ConfigLocationCheckTest` (6 tests).
- Expected: a folder named in `spring.config.additional-location` or `spring.config.location` (with or without `file:`, also through the variable `SPRING_CONFIG_ADDITIONALLOCATION`) stops the start with a message that names the folder, says "is a folder, not a file" and mentions `docker run -v`; files, locations ending in `/`, `optional:` and `classpath:` locations pass; the check is registered in `META-INF/spring.factories` and stops a real `SpringApplication` start; a missing file already stops the start in Spring Boot ("cannot be found").
- Did not compile before the implementation. Found when a `docker run -v` of a file that did not exist on the host made Docker create an empty folder, and the bridge started without users.

### T-190 The workflows pull no image from Docker Hub
- Class: `build.WorkflowRegistriesTest` (2 tests).
- Expected: `ci.yml` and `release.yml` set `TRIVY_IMAGE` to `ghcr.io/aquasecurity/trivy@sha256:...` and never name `aquasec/trivy`; a step "Pull Trivy" pulls it with a loop of five attempts and pauses before the first `docker run` of Trivy; both workflows derive `JDK_IMAGE` from the `Dockerfile`'s `ARG JDK_IMAGE` with the prefix `mirror.gcr.io/library/`, pass it to every `docker build`, and the release passes it to `build-push-action` as a build argument.
- Failed before the change (Trivy came from Docker Hub). Found when the 0.2.1 release failed at the Trivy pull with "connection reset by peer".

### T-191 The web UI is set up for htmx 4
- Class: `ui.HtmxSetupTest` (5 tests).
- Expected: the pom uses htmx 4; the `htmx-config` meta element of `layout.html` sets `includeIndicatorCSS: false`, `noSwap: [204,304,"4xx","5xx"]` and `defaultTimeout: 0` and no htmx 2 names (`includeIndicatorStyles`, `allowEval`, `allowScriptTags`); `omb.js` listens to `htmx:after:settle`, not `htmx:afterSettle`; no container element without a request of its own sets `hx-target`, `hx-swap`, `hx-trigger`, `hx-confirm` or `hx-include` without `:inherited`, and the configuration form sets `hx-target:inherited="#workspace"` and `hx-swap:inherited="outerHTML"`; the eight Edit and Remove buttons with a `name` are `type="button"` and `omb.js` adds their name and value to the request in `htmx:config:request`.
- Failed before the migration (4 of 4). The fifth test was added after the live check found that Edit opened an empty "New route" form and Remove answered 400 under htmx 4; it failed before the `omb.js` fix.

### T-192 Ansible role omb_kubernetes: Helm values and tasks
- Script: `deploy/ansible/tests/test_omb_kubernetes.py` (9 tests), renders `templates/helm-values.yml.j2` with the role's defaults and reads `tasks/main.yml`; runs with the other role tests.
- Expected: `omb_version` equals the pom version and becomes `image.tag`, the chart is `oci://ghcr.io/tokitaari/charts/omb`; `omb_config` becomes `config`; with passwords for RabbitMQ, IBM MQ, the database, the migration user, OIDC and an SMB share, the values name only `existingSecret: omb-credentials` and `extraEnv: [OMB_SMB_NAS_PASSWORD]` (the keys the chart reads itself are not repeated) and hold no password; the credentials checksum is the pod annotation `omb.tokitaari.io/credentials-checksum`; `external` sets `database.url`/`username` and `postgresql.enabled: false`, `cloudnativepg` sets `postgresql.enabled: true` without `database`; every derived key exists in the chart's `values.yaml`; every task that handles the credentials has `no_log`; the Helm task installs `{{ omb_chart }}` in version `{{ omb_version }}` with `wait` and `atomic`.
- First run before the implementation: all 9 failed (no role).

### T-193 to T-198 Kubernetes with the Ansible role, end to end
- Script: `e2e/kind-e2e-ansible.sh`, kind cluster `omb-e2e`, a local registry (`registry:3`) on `localhost:5001` instead of ghcr.io, RabbitMQ and PostgreSQL from `e2e/infra.yaml` in the namespace `omb-infra`, the bridge in `omb-ansible` with a RabbitMQ route `k8s.in` -> `k8s.out` (upper case) and IBM MQ switched off.
- T-193: `helm package` and `dev/publish-chart.sh` push the chart and print `localhost:5001/charts/omb@sha256:...`; the role installs it from there: release `omb-<version>` `deployed`, pod ready, the Secret `omb-credentials` holds exactly `OMB_DB_PASSWORD` and `RABBITMQ_PASSWORD`, and `helm get values -a` shows no password.
- T-194: a second run reports `changed=0` and makes no new revision.
- T-195: a message `hello from ansible` arrives in `k8s.out` as `HELLO FROM ANSIBLE`.
- T-196: adding `OMB_TEST_TOKEN` to `omb_secrets` replaces the pod; the new pod gets `OMB_TEST_TOKEN` from the Secret.
- T-197: a run with an image tag that does not exist fails after `omb_kubernetes_wait_timeout` (90 s); Helm's last revision is `deployed`, "Rollback to <previous>", the deployment runs `omb:<version>` again and is ready.
- T-198: `omb_kubernetes_state=absent` removes the release and the Secret and keeps the namespace.
- Not covered: pushing to ghcr.io and the cosign signature of the chart (they need the release workflow's identity); see the manual checks.

### T-199 The Argo CD example installs the released chart
- Script: `deploy/helm/omb/tests/test_gitops_examples.py` (class `ArgoCdExampleTest`, 3 tests), run with the chart tests.
- Expected: `deploy/gitops/argocd/application.yaml` is an Argo CD `Application` for chart `omb` from `ghcr.io/tokitaari/charts` (the repository the release workflow pushes to) with `targetRevision` equal to the chart version; `repository.yaml` is a repository Secret of type `helm` for the same URL with `enableOCI: "true"`; the example's `valuesObject` uses `existingSecret: omb-credentials`, holds no password values and renders with the chart into ConfigMap, Deployment, NetworkPolicy and Service (no chart Secret).


### T-200 RHEL role on Rocky Linux 9: dnf and firewalld
- Script: `e2e/rhel-quadlet-e2e.sh` with `HOST_IMAGE=omb-e2e/rocky9` (`e2e/rhel/Dockerfile.rocky9`: Rocky Linux 9 with systemd, dnf, firewalld enabled and Podman with `container-selinux` from AppStream); runs right after T-180 when the target host has `/etc/redhat-release`, and T-180 to T-186 run on Rocky as well.
- Expected: the role's dnf task runs (`ok`, packages present) and `podman` and `container-selinux` are installed; firewalld runs; `8080/tcp` is open at runtime and permanently, the management port `8081/tcp` is not.
- First run: passed together with T-180 to T-186 on Rocky Linux 9.9.


### T-203 SELinux enforcing on a RHEL 9 host: containers confined, no denials
- Script: `e2e/rhel-quadlet-e2e.sh` with `TARGET=local`. Run it as root on a RHEL 9, Rocky Linux 9 or AlmaLinux 9 VM. The steps are in `docs/testing/rhel-vm.md`. T-180 to T-186 and T-200 run first on the same machine. In this mode, the script applies the role to localhost, downloads the published images and builds the broken image of T-186 with `podman build`.
- Expected: `getenforce` shows `Enforcing`. `omb` and `omb-postgres` have the process label `container_t` (also in `ps -eZ`). The volume `omb-postgres` and the configuration folder at `/config` (`/etc/omb`, mounted with `:Z`) have the label `container_file_t`. `ausearch -m AVC,USER_AVC,SELINUX_ERR -ts <start of the test>` finds no records.
- First runs: In a Rocky Linux 9.9 container in this mode, all checks to T-186 passed. T-203 failed, as necessary ("SELinux is Disabled"). In an emulated Rocky Linux 9.9 VM (QEMU without KVM, `Enforcing`), the SELinux commands gave the correct labels. `ausearch` accepted the start time (date and time as two arguments). With the `dontaudit` rules off, `ausearch` found denials. On 2026-12-15, the full test passed on a CIS Level 2 Rocky Linux 9.9 VM in UTM with release 0.3.4 (refer to the manual checks).

### T-204 The kickstart file of the CIS Level 2 test VM
- Script: `e2e/rhel/tests/test_kickstart.py` (class `RockyCisKickstartTest`, 16 tests, and class `GuideBootOptionTest`, 2 tests). Run it with `python3 -m unittest discover -s e2e/rhel/tests`. It needs pykickstart.
- Expected: `e2e/rhel/rocky9-cis-l2.ks` is a valid RHEL 9 kickstart file. SELinux is enforcing. Firewalld is on and allows SSH. The file does not use the OpenSCAP add-on. It installs `openscap-scanner` and `scap-security-guide`, and its `%post` script applies `xccdf_org.ssgproject.content_profile_cis` from `ssg-rl9-ds.xml` with `oscap xccdf eval --remediate`. `/home`, `/tmp`, `/var`, `/var/tmp`, `/var/log` and `/var/log/audit` are separate logical volumes with the CIS mount options. `/boot` has `nodev,nosuid,noexec`. `/var/log/audit` has 10 GB or more (CIS Level 2 halts the system when the audit log is full). `/var` has 10 GB or more and gets the free space. The file contains no root password, no user and no boot loader password. The packages come from `dl.rockylinux.org` (BaseOS and AppStream of Rocky Linux 9). `git-core`, `python3.12` and `python3.12-pip` are installed. The installed system boots with `console=tty0`. After the remediation, `%post` masks `bluetooth.service`, `systemd-journal-remote.socket` and `rsyslog.service` (journald is the only logging service), adds a drop-in for `sshd-keygen@.service` that sets mode `0600` on each SSH host key, writes `AllowGroups wheel` to `/etc/ssh/sshd_config.d/`, and sets the date of the last password change of each user that has a password but no date. The guide makes the installer user an administrator. The boot options in `docs/testing/rhel-vm.md` contain `console=tty0` (on ARM64 VMs, Linux uses the serial port by default and the UTM window stays blank) and an `inst.ks=` URL whose path names the kickstart file in the repository.
- First run: failed before the kickstart file existed (8 errors), passed after. The tests for `/boot` and the audit log size failed first and passed after the change. `ksvalidator -v RHEL9` of pykickstart 3.32.15 (the version of Rocky Linux 9.9) also accepts the file. In the first UTM run (0.3.3), the window stayed blank after Ctrl-X until `console=tty0` was added, and a mistyped URL (without `e2e/`) gave `404`. The tests for `console=tty0` in the guide and in the kickstart file failed first and passed after the fix. Then the installer stopped with "SCAP Security Guide not found on the system": the installer image of Rocky Linux has no SCAP Security Guide, so the OpenSCAP add-on cannot operate. The test for the `%post` remediation failed first and passed after the change. In a Rocky Linux 9.9 container, the `%post` script ran (`oscap` exit code 2, as expected). After the 0.3.4 VM run (all 10 checks passed, 9 CIS rules failed before and after the role), the 5 tests for the new `%post` lines failed first and passed after the change. In a Rocky Linux 9.9 container with systemd, the new `%post` lines turned the 6 rules of the kickstart from fail to pass (see the manual checks).

### T-205 The role breaks no CIS Level 2 rule
- Scripts: `e2e/rhel/tests/test_cis_compare.py` (class `CisCompareTest`, 5 tests) `e2e/rhel/tests/test_cis_tailoring.py` (class `CisTailoringTest`, 5 tests) and `e2e/rhel/tests/test_cis_scan.py` (class `CisScanTest`, 3 tests, the function `cis_scan` of `e2e/rhel-quadlet-e2e.sh` with a fake `oscap`). The end-to-end check is in `e2e/rhel-quadlet-e2e.sh` with `TARGET=local` on a host with OpenSCAP and the SCAP Security Guide (`CIS_SCAN=1` makes them necessary).
- Expected: `e2e/rhel/cis-compare.py` reads two OpenSCAP result files. It fails and names each rule that passed before and fails or gives an error after. A rule that failed before or was not applicable does not count. Unreadable files give exit code 2. `e2e/rhel/cis-tailoring.xml` extends the CIS Level 2 Server profile of `ssg-rl9-ds.xml`. It only turns rules off, each with a reason in the comment before it, and it waives `sysctl_net_ipv4_ip_forward` (the Podman bridge network needs forwarding) and `file_permissions_ungroupowned` (the container image layers keep the groups of the images), `ensure_root_password_configured` and `grub2_password` (the kickstart file contains no passwords; each customer sets them in its own installation process). The scan runs with the `PATH` of root, `/usr/sbin:/usr/bin`, not with the `PATH` of the user of `sudo`. Exit code 2 of `oscap` (failed rules) is a result; other exit codes stop the test. The end-to-end test scans with the tailored profile `xccdf_omb_profile_cis_podman` before the role and after all checks. It writes `cis-results/before.xml`, `cis-results/after.xml` and `cis-results/after.html`, and passes when no rule is broken.
- First runs: the unit tests failed before the script and the tailoring file existed, and passed after. `oscap info` accepts the tailoring file. With it, the IPv4 forwarding rule is `notselected`. After the 0.3.4 VM run, the tests for the password waivers and for the `PATH` of the scan failed first and passed after the change. In the Rocky Linux 9.9 test container, the scan before and after the role passed (see the manual checks). Most CIS rules are not applicable in a container, so the full test needs the CIS VM.

### T-206 One command starts the VM test
- Script: `e2e/rhel/tests/test_vm_test_script.py` (class `VmTestScriptTest`, 8 tests). It runs `e2e/rhel-vm-test.sh` in a copy of the folder layout with fake `id`, `sudo`, `getent`, `chown`, `ansible-playbook` and a fake end-to-end script.
- Expected: when the user is not root, the script starts itself again with `sudo`. As root, it uses the Ansible that the user of `sudo` installed with `python3.12 -m pip install ansible` (`~/.local/bin` first on `PATH`, `PYTHONUSERBASE=~/.local`), or else an `ansible-playbook` on the `PATH` of root. When there is no Ansible, it stops with exit code 1 and shows the install command. It runs `e2e/rhel-quadlet-e2e.sh` with `TARGET=local` and `CIS_SCAN=1`, writes the output to `e2e-cis.log`, gives `e2e-cis.log` and `cis-results` to `SUDO_USER` and returns the exit code of the end-to-end test. `docs/testing/rhel-vm.md` installs Ansible without `sudo`, uses `sudo e2e/rhel-vm-test.sh` and checks each CIS mount with its own `findmnt` command.
- First run: failed before the script existed, then the guide tests failed until procedure 2 used the script, then all passed. Cause: in the first UTM run (0.3.3), procedure 2 had three problems. `findmnt` with five paths printed nothing (with more than one path, `findmnt` reads them as source and target). The Ansible installation with `sudo` did not operate. The end-to-end test started in container mode ("build omb-e2e/systemd-podman first"), because it did not get `TARGET=local`. The product owner decided to install Ansible as the user with `python3.12 -m pip install ansible` (no virtual environment). Root can use this installation with `PYTHONUSERBASE`.

### T-207 The role audits the setuid programs that Podman installs
- Script: `deploy/ansible/tests/test_omb_rhel.py` (`test_audit_rules_for_the_setuid_programs_that_podman_installs`, `test_audit_rules_only_where_auditd_is_configured`), run with the role tests. The CIS check of T-205 on the CIS Level 2 VM is the end-to-end check.
- Expected: `omb_audit_privileged_commands` contains `/usr/bin/fusermount3`. `omb-privileged.rules.j2` writes `-a always,exit -F path=<program> -F perm=x -F auid>=1000 -F auid!=unset -F key=privileged` for each program that exists. The task writes `/etc/audit/rules.d/omb-privileged.rules` (mode `0600`) only when `/etc/audit/rules.d` exists, and notifies the handler `Load the audit rules` (`augenrules --load`, only when `auditd` runs).
- Cause: in the first CIS Level 2 VM run, `audit_rules_privileged_commands` passed before the role and failed after it. Podman pulls in `fuse3`, which installs the setuid program `/usr/bin/fusermount3` without an audit rule (`find / -xdev -perm /6000` before and after `dnf install podman` in Rocky Linux 9.9 shows only this file).
- First run: both tests failed before the template and the task existed, and passed after. `ansible-lint` (production profile) passes.

### T-201 The Argo CD root application applies the examples from Git
- Script: `deploy/helm/omb/tests/test_gitops_examples.py` (class `ArgoCdRootApplicationTest`, 3 tests), run with the chart tests.
- Expected: `deploy/gitops/argocd/root-application.yaml` is an Argo CD `Application` in the namespace `argocd` with a Git source (`repoURL` ending in `.git`, `path`, `targetRevision`, no `chart`), destination namespace `argocd` and automated sync with `prune` and `selfHeal`; `application.yaml` and `repository.yaml` name the namespace `argocd`, so the root application can apply them as they are.
- First run: failed before `root-application.yaml` existed (3 errors), passed after.

### T-202 The chart push is tried again when the registry refuses it
- Class: `dev.PublishChartScriptTest` (3 tests). A fake `helm` first on the PATH fails a given number of pushes with the error ghcr.io gave in the first release run of 0.3.1 (`failed to perform "Tag" on destination: sha256:...: not found`) and counts its calls; `OMB_PUSH_RETRY_DELAY=0` keeps the tests fast.
- Expected: two failures, then success: `dev/publish-chart.sh` exits 0, prints `ghcr.io/tokitaari/charts/omb@<digest>` on stdout, helm ran 3 times and stderr shows helm's error and "attempt 1 of 5", "attempt 2 of 5". Failing every time: exit 1 after 5 calls, nothing on stdout, "ERROR: helm push failed 5 times". Success at once: one call.
- First run: 2 of 3 failed before the retry existed (exit 1 after the first call), all 3 passed after. The same script with a failing fake helm also retried and succeeded under bash 3.2.57 (`mirror.gcr.io/library/bash:3.2`).

### T-208 to T-211 Load-test checker (unit tests)
- Script: `dev/loadtest/tests/test_checker.py` (17 tests), run with `python3 -m unittest discover -s dev/loadtest/tests`. No containers.
- T-208 Test messages: a message made by `checker.make_payload` gives back run, pair, sequence number, send time and size with `parse_payload`, and is intact. A changed byte or a cut body makes it not intact. A file without the `OMB-LOADTEST` line is not a test message. The body is printable ASCII in lines of 100 characters (IBM MQ MQSTR keeps it unchanged).
- T-209 Analysis per pair: all messages in order give no loss, no duplicates and no order errors, and the latencies. A missing number is lost. Each extra copy is one duplicate. A late copy of an older message is a duplicate, not an order error. Arrival order 1, 3, 2, 4 gives one order error (2). The order comes from the arrival time, not from the list order. A damaged copy does not count as delivered. A number that was not sent is reported as unexpected.
- T-210 Latency percentiles: nearest rank; none for an empty list.
- T-211 Traffic plan: sorted send times inside the duration, a Poisson stream near the base rate and one burst of the given size at each burst time (not at the start); no bursts with `burst_every_s` 0. Message sizes are 200 bytes to 200 KB, with more than 0.5 % over 50 KB.
- First run: all 17 failed before `checker.py` had the functions (errors), and passed after.

### T-215 Listing Service Bus dead letters does not keep memory
- Class: `deadletter.ServiceBusDeadLetterStoreMemoryIT` (Service Bus emulator). The test sends 2 messages to the queue `sb.dlq`. A `ServiceBusDeadLetterStore` on this queue lists the dead letters 20 times to warm up, then 300 times more (10 ms apart; when the emulator throttles, the list is tried again after 10 s). Before and after the 300 lists, the test runs the garbage collector three times and measures the heap in use. At the end it removes its 2 messages.
- Expected: the heap grows by less than 10 MiB; the first and the last list both show the 2 messages (and the dead letters that other tests left). The store keeps one open receiver for listing and closes it in `close()`; `DeadLetterService` closes the stores of a configuration that it replaces, and all stores at shutdown.
- First run: failed before the fix (the heap grew by 67,736,032 bytes; each list made a new client with its own AMQP connection, and these stayed in memory). Passed after the fix; the 300 lists then took 2.8 s instead of 47 s.

### T-216 SMB endpoints read the directory from the server at each poll
- Classes: `bridge.SmbSourceUriTest` (2 tests: `usesTheSmbClientSettingsOfTheBridge`, `theSmbClientSettingsSwitchOffDirectoryLeasesAndKeepTheCamelTimeouts`) and `bridge.SmbDirectoryListingIT` (2 tests, Samba container).
- Expected: the URI of each SMB endpoint has `smbConfig=#ombSmbConfig`. The bean `ombSmbConfig` switches off SMB 3 directory leases and keeps the timeouts of Camel (connect 5 s, read, write and transact 60 s). In a running bridge, the SMB source and target of a route use no directory leases, and eight files written one after the other each arrive in less than 6 s; the source directory is empty after that.
- Why: with a directory lease, the SMB client (smbj 0.15) keeps the listing of a directory in memory until the server breaks the lease. In the load test of 2026-12-17 with Samba 4.23, the routes got old listings: they waited the read-lock timeout (11 s) for files that they had already moved, and did not see new files for up to 13 minutes (T-212, T-214, T-217).
- First run: the unit tests did not compile before `SmbClientSettings` existed. Without the bean and the URI option, `SmbDirectoryListingIT#theSourceAndTheTargetUseNoDirectoryLeases` failed (directory leases on for both endpoints); with them, all 4 tests passed. `SmbDirectoryListingIT#eachNewFileIsMovedSoonAfterTheFilesBeforeIt` passed also before the fix: the old listings need the load of T-217.

### T-218 A Service Bus message received during a stop goes back at once
- Classes: `bridge.ServiceBusStopReleaseIT` (2 tests, Service Bus emulator, queues `sb.stop` and `sb.stop.session` with a lock of 60 s) and `bridge.ServiceBusBridgeIT#serviceBusSourcesUseTheReleasingComponent`.
- Test: a Camel route with `ReleasingServiceBusComponent` reads the queue, one message at a time. The test sends `first` and `second`. While the route works on `first` (4 s), the test stops the route. Then a plain receiver reads the queue for up to 30 s. The second test does the same with sessions (session `s1`).
- Expected: only `first` was routed and completed; `second` is available again less than 10 s after the stop (its lock is 60 s), and `first` does not come again. In the bridge, the component `azure-servicebus` is a `ReleasingServiceBusComponent` and all Service Bus sources use its consumer.
- First run: with the original component of Camel, the test without sessions failed (`second` not available within 30 s after the stop). With `ReleasingServiceBusComponent` both tests pass, and the log shows "Gave back Service Bus message ... it arrived while the route stops". The test with sessions also passed with the original component: closing the client releases the session lock, so the message comes back at once (this is why the README recommends sessions for a strict order).

### T-219 An SMB source moves a delivered file to the folder of the day
- Classes: `bridge.SmbSourceUriTest` (`movesDeliveredFilesToAFolderForEachDay`, `deletesDeliveredFilesWithAfterReadDelete`), `bridge.SmbDoneRetentionIT#aDeliveredFileGoesToTheFolderOfTheDay`, `bridge.SmbToRabbitMqBridgeIT` (T-17), `deadletter.DeadLetterResendIT` (T-37).
- Expected: the URI of an SMB source has `move=.done/${date:now:yyyy-MM-dd}/${file:name}`; with `after-read: delete` it has `delete=true` and no `move`. In a running bridge, a delivered file is in `<directory>/.done/<today>` and not in `<directory>` or directly in `.done`.
- Why: in the long soak test of 0.3.6 (2026-12-17), the time for a burst grew from 42 s to 88 s in 4.3 hours. Samba 4.23 needs 71 ms to move a file into a folder with 26,800 files and 2 ms for an empty folder (`smbclient`, 200 files). A local `mv` takes 0.7 ms.
- First run: the tests were written before the implementation; the unit tests did not compile before. All passed after the implementation.

### T-220 done-retention in the configuration
- Classes: `config.BridgeRouteValidationTest#doneRetentionAppliesOnlyToSmbSourcesThatMoveFiles`, `config.ConfigCodecTest#readsAndWritesTheDoneRetentionOfAnSmbSource`, `configstore.DraftEditorTest#editsTheDoneRetentionOfAnSmbSource`, `config.ConfigSchemaTest` (the schema lists `done-retention`).
- Expected: an SMB source accepts `done-retention: 30d`; absent means null. Refused: with `after-read: delete`, on other endpoint types, on a target or a dead-letter endpoint, and below `1d`. YAML with `done-retention: 30d` reads and writes back unchanged. The route form keeps the field for an SMB source and drops it for a RabbitMQ target.
- First run: did not compile before `EndpointDefinition#doneRetention` existed; passed after.

### T-221 The bridge deletes old moved files
- Class: `bridge.SmbDoneRetentionIT` (Samba container, PostgreSQL), test `deletesDayFoldersAndLooseFilesOlderThanTheRetention` and `theBridgeRunsTheRetentionOnASchedule`.
- Setup: route `done-retention` (SMB `dr-in`, `done-retention: 7d`) and route `done-keep` (SMB `dk-in`, no retention). In `dr-in/.done`: folders `2026-01-02` (2 files), `2026-01-03` (1 file), `archive` (1 file), file `loose-old.txt` (changed 2025-12-01) and `loose-new.txt` (changed 2026-01-09). In `dk-in/.done/2025-01-01`: 1 file. A `SmbDoneRetention` with the clock at 2026-01-10 12:00 UTC runs one time.
- Expected: 3 files deleted for `done-retention` only (the folder `2026-01-02` and `loose-old.txt`); `2026-01-03`, `archive` and `loose-new.txt` stay; `dk-in` is not changed. The audit log has `done.expire` for the route with "3 files" and "7d"; `omb.done.files.expired{route=done-retention}` is 3. A second run deletes nothing. The bridge has a `SmbDoneRetention` bean.
- First run: written before the implementation (did not compile); all 3 tests passed after.

### T-129 Bearer tokens become users with roles and a readable name
- Class: `ui.ApiTokensTest#tokensBecomeUsersWithRolesAndAReadableName`.
- Expected: a Keycloak token is named by `preferred_username` (`service-account-omb-deploy`) and gets `ROLE_ADMIN` from `realm_access.roles` (other roles ignored); Entra ID tokens are named by `azp`, else `appid`, else `client_id`, else `sub`; app roles in `roles` are mapped; a token without a role gets none.
- Did not compile before the implementation.

### T-130 The API with bearer tokens from Keycloak
- Class: `ui.ApiTokenIT` (5 tests); Keycloak 26.4 with the realm `omb-api` (`src/test/resources/keycloak/omb-api-realm.json`): clients `omb-deploy` (admin) and `omb-monitor` (viewer) with audience `omb-api`, `other-app` (admin, audience `other-api`); bridge with `audiences=omb-api`, `omb.api.basic-auth=false` and a local admin `ada`.
- Expected: an admin token reads `/api/config` (200) and validates a configuration with `POST` without CSRF token (200, `valid`); stopping and starting a route with the token writes `route.stop` for `service-account-omb-deploy` to the audit log and no `login` entries; a viewer token gets 403 on `/api/config` and 200 on the overview; the `other-app` token (admin role, wrong audience), an invalid token and no token get 401, and refused tokens are audited as user `bearer token` without any token text; `ada` with HTTP Basic gets 401.

### T-131 An issuer without audience is refused
- Class: `ui.ApiTokensTest#anIssuerWithoutAudienceIsRefused`.
- Expected: no issuer and an issuer with an audience pass; an issuer without audience stops the start with a message naming `spring.security.oauth2.resourceserver.jwt.audiences`.

### T-132 Helm chart: bearer tokens and the Basic switch
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_api_bearer_tokens_and_basic_auth_switch`.
- Expected: by default `OMB_API_BASIC_AUTH=true` and no issuer; `api.basicAuth=false`, `api.jwt.issuerUri` and two audiences become `OMB_API_BASIC_AUTH=false`, `SPRING_SECURITY_OAUTH2_RESOURCESERVER_JWT_ISSUER_URI` and indexed `..._AUDIENCES_0_`, `..._AUDIENCES_1_`; an issuer without audiences is refused with "api.jwt.audiences is required with api.jwt.issuerUri".

### T-139 A version that is not released yet passes the checks
- Class: `dev.ReleaseScriptTest#anUnreleasedNextVersionPassesTheChecksAndIsNotReleased`; runs `dev/release.sh -C <temp folder>` on a small project (pom.xml, Chart.yaml, CHANGELOG.md, git repository).
- Steps: pom, chart version and appVersion `0.2.0`, CHANGELOG with an entry under `[Unreleased]` and release `0.1.0`, tag `0.1.0`.
- Expected: `version` prints `0.2.0`; `check` and `pr-check` pass; `plan` prints `none`.

### T-140 Versions that do not fit together are refused
- Class: `dev.ReleaseScriptTest#versionsThatDoNotFitTogetherAreRefused`.
- Expected: `check` exits with 1 and a message naming the file for: `0.2.0-SNAPSHOT` in the pom ("MAJOR.MINOR.PATCH"), a chart `version` or `appVersion` that differs from the pom, `0.3.0` after release `0.1.0` ("0.1.1, 0.2.0 or 1.0.0"), a CHANGELOG release newer than the pom, entries left under `[Unreleased]` of a cut version, a released version without its link at the end, no `## [Unreleased]` section. `pr-check` fails as well.

### T-141 A cut version is released once; then the version must be raised
- Class: `dev.ReleaseScriptTest#aCutVersionIsReleasedOnceAndThenTheVersionMustBeRaised`.
- Steps: pom `0.2.0`, CHANGELOG with sections `0.2.0` and `0.1.0`, tag `0.1.0`; then tag `0.2.0`.
- Expected: before the tag `plan` prints `release`, `notes 0.2.0` and `notes 0.1.0` print exactly their section, `notes 9.9.9` fails naming the version; after the tag `plan` prints `none`, `check` passes and `pr-check` fails with "0.2.0 is already released" and the files to change.

### T-142 This repository's versions fit together
- Class: `dev.ReleaseScriptTest#thisRepositoryPassesTheChecks`.
- Expected: the pom version is `MAJOR.MINOR.PATCH`, `check` passes without output, and if the version has a CHANGELOG section, its release notes have subsections and no other version's heading.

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
- Expected: a message with `orderFile=../keep.txt` goes to the dead-letter queue, `keep.txt` still holds `original` and no other file appears in `fn-header`; a message with `orderFile=day/order-1.txt` is written to `fn-header/inbox/day/order-1.txt`.
- Failed before the fix: the message was not parked (the file was written outside the target directory).

### T-146 Route expressions may only use message data (unit test)
- Class: `config.ExpressionPolicyTest` (55 cases).
- Expected: allowed are all expressions the repository's examples and tests use (`${body}`, `$simple{body.toUpperCase()}`, `${header.type} == 'order'`, `report-$simple{date:now:yyyy}-$simple{header.CamelSpringRabbitmqMessageId}.txt`, `${body.substring(0, 3)}`, `${body} regex '^[0-9]+$'`, ...). Refused with one error naming the token: `${env:...}`, `$simple{env:...}`, `${sysenv.*}`, `${sys.*}`, `${properties:*}`, `${bean:*}`, `${ref:*}`, `${camelContext.*}`, `${exchange.*}`, `${type:*}`, `getClass()`/`.class`, `${exchangeProperty.*}`, nested `${...}`, `${exception.*}`, `${bodyAs(java.io.File)}`, `${variable.*}`, `wait()`, `notify`. The error lists what is allowed. Filter, transform and target file name of every route are checked.
- Background: checked live with Camel 4.24 before the fix: `${env:HOME}`, `${sysenv.HOME}`, `${properties:user.home}`, `${sys.user.home}`, `${camelContext.name}` and `${body.getClass().forName("java.lang.Runtime")}` all evaluate.
- Did not compile before the implementation.

### T-147 Database mode refuses an expression that reads a secret
- Class: `configstore.ConfigReloadIT#invalidOrUnsafeConfigurationIsRejectedAndNothingChanges` (extended).
- Expected: `PUT /api/config` with `transform: "${env:OMB_DB_PASSWORD}"` answers 400 with `omb.routes[2].transform: ${env:OMB_DB_PASSWORD} is not allowed.`; still one version.

### T-148 File mode checks expressions at start
- Class: `configstore.ExpressionPolicyStartTest`.
- Expected: file mode with `${sysenv.OMB_DB_PASSWORD}` does not start ("Cannot start with the route configuration: omb.routes[0].transform: ..."); with `omb.config.unrestricted-expressions=true` it starts; database mode with that setting refuses to start.

### T-149 Probes and metrics on the management port; health details for admins only
- Class: `HealthEndpointIT` (3 tests); `ObservabilityIT`, `bridge.NamedConnectionsIT` and `tls.TlsBridgeIT` set `management.endpoint.health.show-details=always` because they read the components.
- Expected: the web port answers 404 for `/actuator/health` (also for an admin); on the management port anonymous users and viewers see `status: UP` without `components`, admins see the components; `/actuator/health/readiness` is `{"status":"UP"}` without login.

### T-150 Login throttling (unit test)
- Class: `ui.LoginThrottleTest` (6 tests, clock under test control).
- Expected: 5 failures lock the user name for that address only (any case), for 15 minutes, then the count starts again; a successful login resets the count; 20 failures from one address with different names lock the address; failures older than the lock duration are forgotten; `failed` reports when a lock starts.

### T-151 Only slow password hashes for local users (unit test)
- Class: `ui.UiPropertiesTest`.
- Expected: `{bcrypt}`, `{argon2}`, `{pbkdf2}`, `{scrypt}` (also with `@SpringSecurity_v5_8`) are accepted; `{noop}`, `{sha256}`, `{MD5}`, `{SHA-1}`, `{ldap}`, no prefix and an empty hash are refused with a message that shows how to create a bcrypt hash.

### T-152 Failed logins are locked over real HTTP
- Class: `ui.SecurityHardeningIT#repeatedFailedLoginsLockTheUserNameForThatClient`, `#aClientTryingManyUserNamesIsLocked` (with `max-failures=3`, `max-address-failures=6`; client addresses via `X-Forwarded-For` from the trusted local proxy).
- Expected: after 3 wrong form logins from 203.0.113.5 the right password redirects to `/login?locked=15`; HTTP Basic gets 429 with `Retry-After` of about 900 s; the same user from 203.0.113.6 and another user from 203.0.113.5 still log in; the page shows "Too many failed logins. Try again in 15 minutes."; `?locked=<b>x` shows nothing; the audit log has `login.locked` with the address and failed logins carry "(from 203.0.113.5)". 6 Basic failures with different names lock 203.0.113.77 for everyone, not 203.0.113.78.

### T-153 Security headers and no inline code
- Class: `ui.SecurityHardeningIT#pagesCarrySecurityHeadersAndNoInlineCode`.
- Expected: the login page sends the Content-Security-Policy, `Referrer-Policy: same-origin`, a `Permissions-Policy`, `X-Frame-Options: DENY`, `nosniff`; `/js/omb.js` is served without login; `/login`, `/`, `/config` and `/audit` contain no inline `<script>`, no `on...=` handler, no `style="` and no `javascript:`.

### T-154 Session cookie behind a TLS proxy
- Class: `ui.SecurityHardeningIT#behindATlsProxyTheSessionCookieIsSecure`.
- Expected: over plain HTTP the cookie is `HttpOnly; SameSite=Lax` without `Secure`; with `X-Forwarded-Proto: https` it is also `Secure` and HSTS is sent; the login redirect is relative (`/login`).
- T-152 to T-154 were written together with the implementation and not run against `main`.

### T-155 Opening a dead-letter page is audited
- Class: `ui.WebUiIT#operatorReviewsResendsAndDeletesDeadLettersAndAdminSeesTheAuditLog` (extended).
- Expected: an audit entry `dead-letter.view` by `olga` for route `ui-rabbit` with detail `2 dead letters shown`.

### T-156 Dead-letter content can be hidden
- Class: `ui.DeadLetterContentHiddenIT`.
- Expected: with `omb.ui.hide-dead-letter-content=true` the page of a dead letter with body `IBAN DE89 ...` contains neither `IBAN` nor `DE89`, but "Content hidden", the header `ombDeadLetterReason` and the reason `unroutable`.

### T-157 Audit entries are log lines too (unit test)
- Class: `ui.AuditLogTest`.
- Expected: each `record` writes one INFO line of logger `omb.audit`, e.g. `olga dead-letter.resend ok route=orders target=ID:42` and `eve login failed: Bad credentials (from 203.0.113.5)`, with key-value pairs `omb.audit.user`, `.action`, `.outcome`, `.route`, `.target`.

### T-158 No fallback passwords (unit test)
- Class: `config.NoDefaultPasswordsTest`.
- Expected: `application.yml` has `${OMB_DB_PASSWORD}`, `${RABBITMQ_PASSWORD:}`, `${IBMMQ_PASSWORD:}` (empty, for bridges with switched-off default connections) and no other default; `config/dev-local.yml` sets the three passwords of the compose stack.

### T-159 TLS versions and a warning without host name check (unit test)
- Class: `tls.TlsContextsTest#offersOnlyTls12And13`, `#warnsWhenHostNameVerificationIsOff`.
- Expected: the SSL context offers only `TLSv1.3` and `TLSv1.2` (true before the change: the JDK default, now pinned by the test); `verify-hostname: false` logs one WARN, a normal context none. The warning test failed before the change.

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
- Expected: container ports `http` 8080 and `management` 8081; Service ports `http` 8080 and `management` 8081; all probes and the ServiceMonitor use `management`; scrape annotation port `8081`; env `OMB_SESSION_TIMEOUT` (`30m`), `OMB_UI_HIDEDEADLETTERCONTENT` (`false`), `OMB_UI_LOGIN_MAXFAILURES` (`5`), `OMB_UI_LOGIN_MAXADDRESSFAILURES` (`20`), `OMB_UI_LOGIN_LOCKDURATION` (`15m`), each settable.
- Failed before the chart change.

### T-164 Hidden dead-letter content cannot be downloaded
- Class: `ui.DeadLetterContentHiddenIT#theContentIsNotShown` (extended).
- Expected: with `omb.ui.hide-dead-letter-content=true` the page has no *Download* link, `GET /routes/hidden-content/dead-letters/<id>/content` answers 403 without the content, and the audit log has `dead-letter.download` `failed` with detail `content hidden (omb.ui.hide-dead-letter-content)`.
- Failed before the fix (the page offered *Download*, from PR 34).

### T-165 Helm chart: no service account token
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_pod_does_not_mount_a_service_account_token_by_default`.
- Expected: `automountServiceAccountToken: false` in the pod by default, `true` when set.
- Failed before the chart change.

### T-166 Helm chart: optional NetworkPolicy
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_network_policy_is_optional_and_limits_traffic`.
- Expected: no NetworkPolicy by default; with `networkPolicy.enabled=true` ingress to port `http` only from `ingressFrom`, to port `management` only from `metricsFrom`, egress to DNS (53 UDP/TCP) and the `egressPorts`.
- Failed before the chart change.

### T-167 Helm chart: warning for passwords in values
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_notes_warn_when_the_chart_creates_the_secret_from_values`.
- Expected: the install notes warn when the chart creates Secret `omb` from values, and not with `secrets.existingSecret`.
- Failed before the chart change.

### T-168 Database migrations with Flyway
- Class: `idempotency.DatabaseMigrationIT` (PostgreSQL in Testcontainers).
- Expected: a new database gets all tables; a database made by the earlier `schema.sql` (with rows) is marked as version 0 (`0 BASELINE`, `1 SQL`) and keeps its rows; a database with only some of the tables gets the missing ones; with a migration user owning the tables, the bridge's user can insert into `OMB_AUDIT_LOG` but `UPDATE` and `DELETE` fail with `permission denied`.
- Failed before Flyway was added.

### T-169 Helm chart: optional migration user
- Script: `deploy/helm/omb/tests/test_chart.py`, `test_optional_migration_user_owns_the_tables`.
- Expected: no `OMB_DB_MIGRATION_*` env by default; with `database.migrationUsername` the user name as value and the password from key `OMB_DB_MIGRATION_PASSWORD` of the Secret, which the chart fills from `secrets.databaseMigrationPassword`.
- Failed before the chart change.


### T-172 The build makes a CycloneDX SBOM
- Class: `build.SbomTest`.
- Expected: after a clean build, `META-INF/sbom/application.cdx.json` is on the classpath (and in the jar), with `bomFormat` `CycloneDX`, component `omb` and `proton-j` `0.35.0`.
- Failed before the fix: Spring Boot's parent only manages the CycloneDX plugin, so no SBOM was built and the 0.2.0 release workflow stopped at copying it. Locally a leftover file from an earlier build had hidden this.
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

Local docker-compose stack, bridge jar started with two extra routes that always fail: `orders-to-mq` (RabbitMQ `omb.live.in` → IBM MQ `DEV.QUEUE.MISSING`, which does not exist; dead letter RabbitMQ `omb.live.dlq`) and `invoices-to-rabbit` (RabbitMQ `omb.live.in2` → undeclared RabbitMQ queue; dead letter IBM MQ `DEV.DEAD.LETTER.QUEUE`). Prometheus v3.8.0 in Docker scraped the bridge every 5 s with the rule rendered from the chart (`window=5m`).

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

Local docker-compose stack, Keycloak 26.4 on port 8180 with realm `omb` (`src/test/resources/keycloak/omb-realm.json`), bridge jar with local users `ada` (admin) and `vera` (viewer, both bcrypt) and OIDC registration `sso`. Routes: `orders-to-mq` (RabbitMQ → missing IBM MQ queue, dead letter RabbitMQ) and `mq-to-rabbit`. Driven with Playwright in Chrome.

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

Local docker-compose stack, bridge jar with `omb.config.source=database`, seed `OMB_CONFIG_SEEDFILE=file:/tmp/live/cfg-app.yml` (the same file as the application configuration, like the Helm chart), `OMB_SMB_NAS_PASSWORD` set, local users `ada` (admin) and `olga` (operator). Routes `orders` (RabbitMQ → RabbitMQ) and `files` (RabbitMQ → SMB). Driven with curl and the RabbitMQ management API; screenshots with Playwright in Chrome.

| Check | Result |
|---|---|
| Seed `config/example-routes.yml` (password default `${OMB_SMB_PASSWORD:omb-secret}`): start refused with "Cannot start with the seed file ...: omb.smb.local.password: write a reference ..."; nothing stored | OK |
| First version of this check stored the unsafe seed as version 1 before checking it, which would block every later start; fixed and covered by T-62 | fixed |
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
| First version sent every field of the form, so a RabbitMQ target got `message-format: mqstr` and was refused, and hidden fields stayed visible (CSS `display:block` beat `hidden`); fixed, covered by T-63 | fixed |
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

Local docker-compose stack with `--profile servicebus` (emulator on `localhost:5673`), bridge in database mode seeded with
routes `sb-orders` (queue `omb.in` → RabbitMQ), `to-azure` (RabbitMQ → queue `omb.out`, duplicate detection) and
`sb-events` (topic `omb.events`/`omb` → IBM MQ `DEV.QUEUE.2`), connection `local` as `${OMB_SERVICEBUS_LOCAL_CONNECTION_STRING}`.

| Check | Result |
|---|---|
| `order 1..3` sent to `omb.in` arrive in order in `omb.live.sb.orders`; `omb.in` is empty afterwards | OK |
| `invoice 7`, `invoice 8` published to RabbitMQ arrive in `omb.out` in order (RabbitMQ messages without id get `MessageId` `no-id:...`) | OK |
| `event A`, `event B` published to the topic arrive in `DEV.QUEUE.2` | OK |
| Editor: Service Bus connection `azure` (Entra ID) added with the form; route form with type `servicebus`, topic, subscription, sessions; the hidden SMB connection field is disabled and not sent | OK |
| Connection test: all emulator endpoints OK; the session source on the unreachable `contoso.servicebus.windows.net` first showed OK ("no session waiting"), now fails with "no answer from Service Bus within 10 s" (fixed, see T-77) | Fixed |
| Applying route `sessions-demo` (session queue `omb.sessions` → RabbitMQ) through the API gives version 2 without restart; 6 messages in sessions `kunde-1` and `kunde-2` arrive, each session in order | OK |

Screenshots: `omb/service-bus/01` to `05` in the project files.

## Manual live checks (Service Bus dead letters)

Local docker-compose stack with `--profile servicebus`, database mode, route `orders` (RabbitMQ → missing queue, dead letters in Service Bus `omb.dlq` with `retention: 1h`) and `events` (topic `omb.events`/`omb` → missing queue, dead letters in `omb.dlq.events`).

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
| Found while checking the first draft: a second file with `omb.routes` replaced the example routes instead of adding to them (guide now copies the example routes); `-Dspring-boot.run.arguments` splits the file list at commas (guide now uses the environment variable); `mkdir outbox` fails because the bridge already created it (removed) | fixed in the guide |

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
| macOS shell (2026-12-10): the script of PR #17 run with GNU bash 3.2.57 (container image `bash:3.2` with curl and docker compose) stops with `PAIRS: bad array subscript` and "Samba does not list the new shares", exit code 1 | reproduced |
| zsh 5.9 (2026-12-10): `echo a # b` pasted into an interactive zsh prints `a # b`; the loopback command of the guide from PR #17 pasted with its comment fails with `unknown option: #` | reproduced |
| Section 8 of `docs/start-dev.md` pasted block by block into an interactive zsh 5.9 after `docker compose --profile servicebus down`: `up -d --wait`, setup exit code 0, bridge with six routes, `--verify` PASS for all three pairs; `source dev/loopback-setup.sh` in zsh refuses with a message and leaves the shell running; `zsh dev/loopback-setup.sh --dry-run` runs with bash | OK |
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
| First runs of the end-to-end test | | Found and fixed: the health check as plain string needs `/bin/sh`, which the image does not have, so the bridge never became healthy and systemd killed it after the start timeout; now exec form |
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

kind cluster in the cloud build environment, Argo CD v3.6.6 (upstream `install.yaml`), Gitea 1.25 as
the Git server, RabbitMQ and PostgreSQL in the namespace `messaging`. The root application watched
`apps/` of a Gitea repository holding `repository.yaml` and a copy of `application.yaml` (no IBM MQ or
SMB share, local user `ada`, a branding title). Argo CD pulled the chart `0.3.0` from
`ghcr.io/tokitaari/charts`; the images `ghcr.io/tokitaari/omb:0.3.0` and `0.2.1` were pulled from
ghcr.io on the host and loaded into kind (the cluster nodes have no direct internet access there).
Screenshots in the project files under `omb/argocd-sync/`.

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
| `sudo e2e/rhel-vm-test.sh` as a sudo user in the Rocky Linux 9.9 test container (checkout of 0.3.3 with the new script, Ansible from `python3.12 -m pip install ansible` as the user, `getenforce` hidden) | Script finds the user's Ansible, T-180 to T-186, T-200 and T-205 pass, log and `cis-results` owned by the user | All 9 passed (0 CIS rules broken), files owned by the user |
| `sudo e2e/rhel-vm-test.sh` in the Rocky Linux 9.9 test container with `audit` installed, after the audit rule and the second waiver (role files of this change on release 0.3.3) | T-180 to T-186, T-200 and T-205 pass; `/etc/audit/rules.d/omb-privileged.rules` holds the rule for `/usr/bin/fusermount3` | All 9 passed, rule file written (mode 0600), second run `changed=0` |
| `TARGET=local CIS_SCAN=1 e2e/rhel-quadlet-e2e.sh` on the CIS Level 2 Rocky Linux 9 VM from `e2e/rhel/rocky9-cis-l2.ks` | All 10 checks pass | 2026-12-14, Rocky Linux 9.9 aarch64 in UTM, release 0.3.3: T-180 to T-186, T-200 and T-203 passed (SELinux Enforcing, `container_t`, no AVC denials). T-205 failed: 2 rules broken, 362 pass and 12 fail or error after. `audit_rules_privileged_commands`: Podman installs `fuse3` with the setuid program `/usr/bin/fusermount3`, which has no audit rule. `file_permissions_ungroupowned`: files in the container image layers under `/var/lib/containers/storage/overlay` have groups 42 and 43 of the images. |
| `sudo e2e/rhel-vm-test.sh` on a new CIS Level 2 Rocky Linux 9.9 aarch64 VM in UTM, installed with the 0.3.4 kickstart, release 0.3.4 | All 10 checks pass | 2026-12-15: all 10 passed. T-203: SELinux Enforcing, `container_t`, no AVC denials. T-205: 0 rules broken, 364 pass and 9 fail or error after (the rules that failed already failed before the role). |
| The new `%post` lines of the 0.3.5 kickstart in a Rocky Linux 9.9 container with systemd (`bluez`, `rsyslog`, `systemd-journal-remote` active, user `admin` in `wheel` without a password change date, SSH host keys from `sshd-keygen@.service` with mode 0640), then `oscap xccdf eval --rule` with the tailored profile for the 10 rules of the 0.3.4 run | The rules of the kickstart pass | 2026-12-15: before, 5 rules failed (`service_bluetooth_disabled`, `socket_systemd-journal-remote_disabled`, `file_permissions_sshd_private_key`, `sshd_limit_user_access`, `accounts_password_last_change_is_in_past`; `ensure_journald_and_rsyslog_not_active_together` is not applicable in a container). After, all pass: keys `0600`, units masked, `sshd -T` shows `allowgroups wheel`, only journald active. With `~/.local/bin` in `PATH`, `root_path_all_dirs` fails; with `/usr/sbin:/usr/bin` it passes. A full scan with the tailoring file shows the two password rules as `notselected`. |

## Results

| Date | Commit | Command | Result |
|---|---|---|---|
| 2026-12-09 | eff554e | `mvn verify` | 4 run, 0 failures, 0 errors, 0 skipped |
| 2026-12-09 | step 2 branch | `mvn verify` | 7 unit + 9 integration run, 0 failures, 0 errors, 0 skipped |
| 2026-12-09 | MQSTR/dedup branch | `mvn verify` | 9 unit + 14 integration run, 0 failures, 0 errors, 0 skipped |
| 2026-12-09 | SMB branch, before caching fix | `mvn verify` | 28 unit + 19 integration run, 1 failure, 1 error: `IbmMqToRabbitMqBridgeIT` hit a `NullPointerException` in the IBM MQ client (`JmsConnectionKeepAliveThread`) while connections were opened and closed per operation; the second failure was a consequence (leftover messages) |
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
| 2026-12-09 | dead-letter retention branch, first run | `mvn verify` | 68 unit + 56 integration run, 3 errors: `WebUiIT` (2) hit a `NullPointerException` because the route's retention lookup mapped a missing retention to `null` before `findFirst()`; `SmbToRabbitMqBridgeIT` timed out once (passed alone afterwards) |
| 2026-12-09 | dead-letter retention branch, after the fix | `mvn verify` | 124 run (68 unit + 56 integration), 0 failures, 0 errors, 0 skipped |
| 2026-12-09 | azure-service-bus branch | `mvn verify` | 148 run (84 unit + 64 integration), 0 failures, 0 errors, 0 skipped; afterwards `ServiceBusBridgeIT` (7) and `ConnectionTesterIT` again after the connection-test fix, all passed (the new unit tests did not compile before the implementation) |
| 2026-12-09 | azure-service-bus branch | `python3 -m unittest discover -s deploy/helm/omb/tests` | 17 run, all passed (T-78 failed before the chart change) |
| 2026-12-09 | service-bus-dead-letters branch | `mvn verify` | 152 run (84 unit + 68 integration), 0 failures, 0 errors, 0 skipped (T-79 did not compile before the store existed) |
| 2026-12-09 | dev-quickstart branch | `mvn verify` | 163 run (86 unit + 77 integration), 0 failures, 0 errors, 0 skipped (T-81 failed before the files existed; T-80 fails when `ada` is not admin in `config/dev-local.yml`) |
| 2026-12-10 | loopback-setup branch | `mvn verify` | 173 run (96 unit + 77 integration), 1 failure: `ServiceBusBridgeIT.queueMessagesAreForwardedInOrderAndCompleted` peeked `sb.in` right after the 30th message reached RabbitMQ and found it not yet completed (failed again in 2 of 2 single runs, passed once without the branch changes, which do not touch it). The bridge completes the Service Bus message after the exchange has finished, so the test now waits up to 10 s for the queue to be empty |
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
| 2026-12-11 | tls-editor branch, first full run | `mvn verify` | 159 unit tests passed; the integration run hung in `TlsConnectionsIT.ibmMqVerifiesHostNameAndPeerName`: `REFRESH SECURITY TYPE(SSL)` on QM3 did not return for over 10 minutes while the local compose stack ran as well (no channel was running). The same two TLS classes passed together afterwards, so this looks like a rare hang of the queue manager, not of the change |
| 2026-12-11 | tls-editor branch, second full run (compose stack stopped) | `mvn verify` | 270 run (159 unit + 111 integration), 0 failures, 0 errors, 0 skipped |
| 2026-12-11 | shared-dead-letters branch | `mvn verify` | 279 run (164 unit + 115 integration), 0 failures, 0 errors, 0 skipped (T-97 to T-100 and the changed T-82 failed before the implementation; see T-101 for the Service Bus class) |
| 2026-12-11 | message-errors branch | `mvn verify` | 299 run (177 unit + 122 integration), 2 failures: `DeadLetterDetailsIT` (T-31, T-32) used a failing transform to test retries, which is now a message error parked after one attempt. The test now uses a missing target queue; `DeadLetterDetailsIT` alone afterwards: 2 run, 0 failures. The new tests T-102 to T-108 failed before the implementation (T-102: 6 of 8) |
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
| 2026-12-18 | Daily `.done` folders and `done-retention` (0.3.7) | `mvn test -Dtest=SmbSourceUriTest,BridgeRouteValidationTest,ConfigCodecTest,DraftEditorTest,ConfigSchemaTest`; `mvn verify` with `SmbDoneRetentionIT`, `SmbToRabbitMqBridgeIT`, `DeadLetterResendIT`; live run T-222 | 52 unit tests and 9 integration tests passed (T-219 to T-221 new); live run T-222 passed |
| 2026-12-18 | Documentation in Simplified Technical English (0.3.7) | `mvn test -Dtest=DocsStyleTest,DevSetupTest`; the full `mvn test`; a script that compares the code blocks, code spans and links of the old and new guides | 9 tests passed (T-223 to T-225 new; they failed before the rewrite). The script found no lost code block line, code span or link, except the duplicate Helm commands, the incorrect `IBMMQ_QUEUE_MANAGER` and the links to the removed `docs/kubernetes-deployment.md` |
| 2026-12-18 | CHANGELOG in Simplified Technical English (0.3.7) | `mvn test` (also `DocsStyleTest`, `ReleaseScriptTest`); `dev/release.sh check` and `notes`; the script that compares code spans and links | 342 run, 0 failures (T-224 and T-225 failed on `CHANGELOG.md` before the rewrite); release script check passed; no code span or link lost |

## Manual live checks (named RabbitMQ and IBM MQ connections)

Run against `docker compose up -d`, a second RabbitMQ broker (`localhost:5682`, user `omb`) and a
second IBM MQ queue manager `QM2` (`localhost(1424)`), bridge in database mode with
`config/dev-local.yml` and `OMB_RABBITMQ_PARTNER_PASSWORD` / `OMB_IBMMQ_CENTRAL_PASSWORD` set:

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
| *Test connections* with a draft of broken connections (another CA, host `127.0.0.2`, no client certificate, TLS on port 5672, IBM MQ peer name `CN=other-qm`, IBM MQ with another CA) | The working route is OK; each broken endpoint shows its readable sentence (untrusted, host name, client certificate, no TLS on the port, reason 2398, untrusted) | Passed (05) |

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

Run with `docker compose up -d --wait`, queue `DEV.LIVE.SMALL` with `MAXMSGL(1000)` on QM1, and the bridge in database mode seeded with two routes: `live-transform` (RabbitMQ `live.in` → `live.out`, transform `$simple{body.substring(5)}`, retry forever) and `live-mq-size` (RabbitMQ `live.mq.in` → IBM MQ `DEV.LIVE.SMALL`, 5 retries from 10 s); both park dead letters in the shared RabbitMQ queue `live.dlq`. Signed in as `ada`. Screenshots in the project files under `omb/message-errors/`.

| Check | Expected | Result 2026-12-11 |
|---|---|---|
| Publish `abc`, `1234567` to `live.in` and a 2000-byte message and `small` to `live.mq.in` | Within 4 s: `live.out` holds `67`, `DEV.LIVE.SMALL` holds 1 message, `live.dlq` holds 2 messages | Passed |
| Dead-letter page of `live-transform` | Only `abc`, marked *Message error, not retried*, "1 attempt", reason names the transform | Passed (01) |
| Dead-letter page of `live-mq-size` | Only the 2000-byte message, marked *Message error, not retried*, reason 2030 `MQRC_MSG_TOO_BIG_FOR_Q` | Passed (02) |
| Route form: enter `java.lang.NumberFormatException` in *Also park at once* and save to the draft | The draft contains `dead-letter-immediately-on` | Passed (03, 04) |
| Found during the check | The page said "1 attempts"; now "1 attempt" | Fixed |

## Manual live checks (web UI branding)

Run with `docker compose up -d --wait` and two bridges with `config/example-routes.yml` and
`config/dev-local.yml`: one without branding on port 8080, one on port 8081 with
`config/branding-example.yml`, the files of `dev/branding-example` and the Inter font
(`@fontsource/inter`, regular and bold WOFF2, not part of the repository) as `font.family`,
`font.regular` and `font.bold`. Chromium (Playwright) at 1280x800, light and dark color scheme,
signed in as `ada`. Screenshots in the project files under `omb/branding/`.

| Check | Expected | Result 2026-12-11 |
|---|---|---|
| Default login and overview | Look as before; footer "Version 0.1.0-SNAPSHOT"; favicon `/favicon.svg`; outlined *Stop* buttons | Passed (01, 02) |
| ACME login page | Logo on the navigation color, PROD badge, title, welcome text in two lines, red *Log in* button, footer with text, 2 links, version and "Powered by" | Passed (03) |
| ACME overview and configuration | Logo only, PROD badge, `#1a1a1a` navigation bar with the red line from `custom.css`, page `#f7f7f7`, font Inter 400 and 700 loaded, tab title `[PROD] Overview · ACME Message Hub` | Passed (04, 08) |
| ACME and default in dark mode | Dark page; ACME keeps its navigation bar `#1a1a1a`, primary `#ff6b81`; default uses the built-in dark palette | Passed (05, 06, 07) |
| Browser console and network on all 8 pages | No errors, no failed requests | Passed |
| Start with `colors.primary=red` | Start fails: "omb.branding.colors.primary must be a color like #rrggbb, not 'red'" | Passed |
| Start with navigation `#999999` on `#777777` | Starts; one warning "Branding: omb.branding.colors.nav-text #999999 on omb.branding.colors.nav-background #777777 has a contrast of 1.6:1 ..." | Passed |
| Footer logo `group.svg` with alt text and link (added later the same day) | Logo right after "ACME Corp · IT Operations", loaded, alt and tooltip "Member of the Example Group", link `https://group.example/`, readable in light and dark mode, no console errors | Passed (09) |
| Found during the check | In dark mode the built-in palette replaced the brand's navigation color; a white logo was invisible on the white login card; with a red brand color *Edit* and *Remove* looked alike; the contrast warning was repeated under `colors-dark` | Fixed (T-110, T-114 extended; login logo on the navigation color; outlined destructive buttons) |

## Manual live checks (security hardening)

Run with `docker compose up -d --wait` and the bridge in database mode
(`config/dev-local.yml` plus `omb.config.source: database`, `omb.ui.hide-dead-letter-content: true`),
seeded with route `live-orders` (RabbitMQ `live.in` to the missing queue `live.missing`, transform
`${body.trim()}`, dead letters in `live.dlq`) and a named RabbitMQ connection `partner` with
`verify-hostname: false`. Chromium (Playwright) at 1280x800. Screenshots in the project files under
`omb/security-hardening/`.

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

Run with `docker compose --profile keycloak up -d --wait postgres rabbitmq samba keycloak` (dev realm with the new
groups and users) and the bridge with `config/dev-local.yml` and `config/dev-oidc.yml` without its `omb.ui.oidc`
block; the role settings came from indexed environment variables as the Helm chart sets them
(`OMB_UI_OIDC_ROLESCLAIMS_0_=roles`, `..._1_=groups`, `OMB_UI_OIDC_OPERATORROLES_0_=omb-operator`,
`..._1_=/IT/omb-operators`, `OMB_UI_OIDC_ADMINROLES_0_=omb-admin`, `OMB_UI_OIDC_VIEWERROLES_0_=omb-viewer`).
Chromium (Playwright). Screenshots in the project files under `omb/oidc-groups/`.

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

Run with `docker compose up -d --wait postgres rabbitmq samba` and the bridge with `config/dev-local.yml` and a
route whose dead-letter endpoint is the SMB directory `dlq-live`, holding a 131-byte PDF and a JSON file with
umlauts (uploaded with `smbclient`). Chromium (Playwright), signed in as `otto` (operator), then `ada`.
Screenshots in the project files under `omb/dead-letter-content/`.

| Check | Expected | Result 2026-12-11 |
|---|---|---|
| Dead-letter page | The PDF shows "Binary content, 131 bytes", the JSON its text; each has *Resend*, *Download*, *Delete* | Passed (01) |
| Content opened | PDF as hex dump with ASCII column (`%PDF-1.4`), JSON as readable text with `Müller GmbH` | Passed (02) |
| *Download* of the PDF | File `invoice-2026-0815.pdf`, byte-for-byte equal to the uploaded file; no console errors | Passed |
| Audit log as `ada` | `otto`, `dead-letter.download`, route and file name, "131 bytes" | Passed (03) |

## Manual live checks (releases)

Run on the releases branch with the steps of `.github/workflows/release.yml` that do not publish:
the packaging step as a script with `VERSION=0.1.0`, then `docker build` (linux/amd64 only; the
arm64 build needs QEMU, which this environment cannot install) and the image started with
`docker compose up -d --wait`, `config/example-routes.yml` and `config/dev-local.yml`, signed in as
`ada`. Screenshots in the project files under `omb/releases/`.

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
| Seen during the check (also with the old image) | | The IBM MQ client cannot create its log file `mqjms.log` in the read-only `/app` and says so once at start; messages are not affected |

## Manual live checks (htmx 4 migration)

Script `ui-check.js` (Playwright, in the project files under `omb/htmx4/`), run against the bridge
with `config/example-routes.yml` and `config/dev-local.yml` and the compose stack (PostgreSQL,
RabbitMQ, IBM MQ), once with htmx 2.0.11 (main) and once with htmx 4.0.2.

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
- 2026-12-17: passed. 6,695 messages, 0 lost, 0 duplicates, 0 out of order, 0 damaged, 0 dead letters. Heap in use below 82 MiB, RSS flat at about 438 MiB after 15 minutes. Peak 20 to 40 messages per second for each pair. Finding: the SMB source of DPCU2 did not read new files for 577 s and 806 s after two bursts, without a log line (p95 latency of DPCU2: 579 s).

### T-213 Failure test
- Command: `python3 dev/loadtest/loadtest.py --name failures --duration 47m --failures dev/loadtest/failures-all.txt --config file:config/loopback-test.yml,file:dev/loadtest/routes-retry-forever.yml,file:config/dev-local.yml`.
- Expected: after each kill, pause or restart of RabbitMQ, IBM MQ, the Service Bus emulator, PostgreSQL, Samba and the bridge, all messages arrive one time, complete and in order; no dead letters.
- 2026-12-17: 5,847 messages, 0 lost, 0 duplicates, 0 damaged, 0 dead letters. 1 out of order: Service Bus message 871 was received by the bridge when it stopped (SIGTERM); its lock held it back for 60 s while the new bridge delivered 872 to 886. Fixed in 0.3.6 (T-218).

### T-214 API and web UI under load
- Commands: `loadtest.py --name api --duration 20m --burst-every 5m` with `dev/loadtest/api-load.yml` (database mode, bearer tokens from Keycloak), and at the same time `python3 dev/loadtest/apiload.py --duration 900` (20 web UI users, 5 bearer-token clients, a configuration change every 60 s, IBM MQ refuses puts for 30 s and an operator resends the dead letters).
- Expected: no request fails; the configuration changes and the resends lose and duplicate no message; only the resent messages arrive out of order.
- 2026-12-17: passed. 27,557 requests (30.6 per second), 0 errors; p95 below 0.4 s for all pages, p99 of `GET /` 5.2 s (max 10.4 s). 11 configuration changes applied (one `PUT` took 11 s). 3 dead letters resent; they were the only 3 messages out of order. 4,045 messages, 0 lost, 0 duplicates. Heap in use up to 376 MiB, RSS up to 904 MiB. Finding: a memory leak. In a second run with the same web load, the heap after a full garbage collection grew from 71 MiB to 352 MiB in 16 minutes; a class histogram showed 1,249 AMQP connections (`TransportImpl`) in memory, one for each dead-letter page view of a Service Bus route (`ServiceBusDeadLetterStore` makes a new client for each call). In the same run, the poll of the SMB route of DPCU1 stopped for more than 10 minutes: all thread dumps show its scheduler thread idle while `smbclient` lists the waiting files.

### T-217 Verification run of the fixes for the memory leak and the SMB poll stop
- Commands: `loadtest.py --name fix2 --duration 30m --burst-every 5m --drain-idle 2m` with `dev/loadtest/api-load.yml` and Camel poll logging at TRACE, and at the same time `apiload.py --duration 1680 --apply-every 0 --dlq-after -1`. The run `fix1` before it had the same settings and only the fix of the memory leak (T-215).
- Expected: each message arrives one time, complete and in order; no SMB source processes a file that it has already moved; the heap does not grow.
- 2026-12-17, run `fix1` (memory leak fixed, directory leases on): heap after a full garbage collection 97 MiB after 25 minutes (was 352 MiB), 4 AMQP connections in memory (was 1,249). The SMB sources processed files that they had already moved 181 times (each time a read-lock timeout of 11 s; 180 timeouts). DPCU2: max latency 649 s. DPCU3: from the 21st minute on, the source only cycled through old entries, and 512 files stayed in `smb_to_DPCU3` at the end of the run (not lost: the next run moved them).
- 2026-12-17, run `fix2` (both fixes): passed. 6,514 messages, 0 lost, 0 duplicates, 0 out of order, 0 damaged, 0 dead letters; the 512 files of `fix1` also arrived. 0 files processed after they were moved, 0 read-lock timeouts. Max latency 47 to 50 s for all pairs (in the bursts of 300 files every 5 minutes). Heap in use below 103 MiB, RSS flat at about 585 MiB. 52,157 web and API requests, 0 errors; p99 of `GET /` 841 ms (5.2 s in T-214).


### T-222 Burst test with folders for each day in .done
- Command: `loadtest.py --name daily --duration 40m --burst-every 5m --drain-idle 2m --jar target/omb-0.3.7.jar --java-opts=-Xmx512m` (bursts of 300 files for each pair, no API load). Each source `.done` had about 27,000 files from the runs before, directly in `.done`.
- Expected: no loss, duplicates or order errors; the time for a burst stays far below the 42 to 88 s of the long soak test of 0.3.6 (T-219).
- 2026-12-18: passed. 9,003 messages, 0 lost, 0 duplicates, 0 out of order, 0 damaged, 0 dead letters, 0 read-lock timeouts, 0 errors. Slowest file of each burst: 4 to 16 s (fix2 of T-217, same bursts with 0.3.6: 47 to 50 s). p50 3.6 to 5.9 s, p95 11.6 to 13.9 s. The burst time still grows with the files in the folder of the day (2,500 to 3,000 for each source after 40 minutes; at this rate, one pair moves about 108,000 files in a day, 10 times the expected volume of 10,000 messages a day).

### T-223 to T-225 Style and links of the guides
- Class: `dev.DocsStyleTest` (4 tests). The guides are the files in `STE_GUIDES`: `README.md`, `docs/start-dev.md`, `docs/installation-guide.md`, `docs/administration-guide.md`, `docs/configuration-reference.md`, `docs/releasing.md`, the two ADRs, `docs/testing/rhel-vm.md`, `docs/testing/load-test.md`, `deploy/ansible/README.md` and, from 0.3.7, `deploy/ansible/CHANGELOG.md` and `CHANGELOG.md`. The checks look only at prose: fenced code blocks, table rows, headings and HTML comments are not checked, and an inline code span counts as one word.
- T-223: each relative link in each Markdown file of the repository goes to a file that exists, and each `#anchor` goes to a heading of the target file (GitHub anchor rules).
- T-224: no sentence of a guide has more than 25 words (the STE limit for descriptive sentences).
- T-225: the guides do not use the words `e.g.`, `i.e.`, `etc.`, `once`, `would`, `should`, `could`, `may`, `might`, `just`, `simply`, `please`, `via`, `utilize` and `in order to`, which STE does not approve or replaces with simpler words. Parts of words with a hyphen, such as `at-least-once`, do not count.
- A fourth test makes sure that the sentence splitter finds a long sentence and ignores code blocks, table rows, headings and code spans, and that the word check finds `e.g.` and `once`.
- CHANGELOG (2026-12-18): with `CHANGELOG.md` in the list, the tests failed on 115 sentences with more than 25 words and 24 words that STE does not approve. After the rewrite, they passed.
- First run (2026-12-18): failed, because the new guides did not exist. With the README of 0.3.6, the tests found 88 sentences with more than 25 words, 45 words that STE does not approve and one broken link.
