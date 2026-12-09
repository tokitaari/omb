# Changelog

All notable changes to Open Message Bridge.
Format: [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), versions follow
[Semantic Versioning](https://semver.org/) - MAJOR: incompatible changes to the route
configuration, the Helm chart values or the database tables, MINOR: new features, PATCH: fixes.

No version has been released yet (the build is `0.1.0-SNAPSHOT`); everything so far is listed
under *Unreleased* and becomes 0.1.0 with the first release. Entries name the pull request that
made the change.

## [Unreleased]

### Added
- Failure details on dead letters (#6): every message moved to a dead-letter endpoint carries
  `ombDeadLetterRoute`, `ombDeadLetterSource`, `ombDeadLetterReason`, `ombDeadLetterFailedAt` and
  `ombDeadLetterAttempts`, as RabbitMQ headers or IBM MQ message properties. On an SMB
  dead-letter directory the details are only in the log.
- Prometheus counter `omb_dead_letters_total{route}` (#6), present with 0 from start-up, and an
  optional `PrometheusRule` in the Helm chart (`metrics.prometheusRule.enabled`) whose alert
  `OmbDeadLetters` fires when a route dead-letters a message.
- Kubernetes deployment (#5): container image (`Dockerfile`, non-root, layered Spring Boot jar)
  and Helm chart `deploy/helm/omb` with exactly one replica and the `Recreate` strategy (each
  route has a single consumer to keep order, so the chart refuses `replicaCount` other than 1),
  routes from a ConfigMap, passwords from an existing or chart-created Secret, read-only root
  file system, liveness, readiness and startup probes, Prometheus scrape annotations and an
  optional ServiceMonitor.
- Health groups for the probes (#5): liveness checks only the application itself, so a broker
  outage never restarts the pod; readiness also checks RabbitMQ, IBM MQ and the database.
- Prometheus metrics at `/actuator/prometheus` with message counters per route (#5).
- End-to-end test in a local kind cluster, `e2e/kind-e2e.sh` (#5): installs the chart next to
  RabbitMQ, IBM MQ, Samba and PostgreSQL and checks delivery, a pod restart with 20 messages in
  flight and a broker outage.
- SMB shares as source and target (#4): connections under `omb.smb.<name>`. As source, each file
  becomes one message, oldest first, read only once it has not changed for one second; hidden
  files are skipped and delivered files are moved to `.done` (`after-read: move`) or deleted
  (`after-read: delete`). As target, each message becomes one file, written under a hidden
  temporary name and renamed when complete; the name comes from `file-name`, the source file or
  a unique default.
- SMB file names containing `: * ? " < > | \` or control characters are rejected (#4); the
  message is retried or parked in the dead-letter endpoint. Otherwise the SMB server stores the
  content in an alternate data stream of an empty file, and the message would be acknowledged
  while its content is effectively lost (found during development with a name such as
  `now:yyyy`). Write Camel expressions in the Spring configuration as `$simple{...}`; Spring
  resolves `${...}` itself.
- Duplicate detection (#3): each route remembers the ids of processed source messages in
  PostgreSQL (table `CAMEL_MESSAGEPROCESSED`) and skips a message it has already delivered; ids
  are deleted after `omb.idempotency.retention` (default 7 days). Messages without an id are
  never treated as duplicates.
- `message-format` for IBM MQ targets (#3): `mqstr` (default) writes plain MQSTR messages without
  JMS header for non-Java receivers, `jms` keeps the JMS RFH2 header.
- Bridge routes (#2): routes are configured under `omb.routes` with source, target, optional
  filter and transformer (Camel Simple), retries with exponential back-off (forever by default)
  and an optional dead-letter endpoint for messages that still fail after the last retry. First
  connectors: IBM MQ and RabbitMQ in both directions.
- Guaranteed delivery and ordering (#2): a source message is acknowledged only after the target
  confirmed it (RabbitMQ publisher confirms with `mandatory`, IBM MQ transacted sessions); every
  route has a single consumer.
- Test catalog `docs/testing/test-catalog.md` (#1): every automated test and manual live check
  with its purpose, steps, expected result and the results of each run.
- Project skeleton: Java 21, Spring Boot and Apache Camel (decision in
  `docs/adr/0001-technology-stack.md`), and `docker-compose.yml` with RabbitMQ, IBM MQ, Samba and
  PostgreSQL for local development.
- `CHANGELOG.md`.

### Changed
- IBM MQ dead letters are always written in JMS format (#6), whatever `message-format` says,
  because IBM MQ drops message properties, and with them the failure details, from plain MQSTR
  messages.
- IBM MQ connections are cached and shared (#4) instead of opened per message; opening and
  closing many connections made the IBM MQ client fail with a `NullPointerException`.
