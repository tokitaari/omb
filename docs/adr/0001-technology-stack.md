# ADR 0001: Technology stack

- Status: Accepted
- Date: 2026-12-09
- Deciders: Nils (product owner)

## Context

Open Message Bridge (OMB) moves messages between heterogeneous endpoints. The first
release must connect SMB (Samba) file shares, IBM MQ and RabbitMQ. Azure Service Bus
follows later. Filters and transformers must be configurable (YAML/JSON and a web UI
are on the backlog).

Requirements that drive the choice:

- Guaranteed delivery, message ordering, then throughput. Expected volume is about
  10,000 messages per day (well below one message per second on average).
- The product is built for a customer, so every connector needs a supported,
  maintained client library.
- Deployment target is Kubernetes; local development runs on Docker.

## Options considered

| Criterion | Java | .NET | Rust |
|---|---|---|---|
| IBM MQ client | Official (IBM MQ Jakarta client) | Official (IBMMQDotnetClient) | Community bindings to the C client only, no IBM support |
| RabbitMQ client | Official | Official | Community (lapin) |
| SMB client on Linux | smbj, used by Apache Camel `smb` | Community libraries only | Community / libsmbclient bindings |
| Integration framework | Apache Camel: filters, transformers, redelivery, idempotency, 300+ components | No equivalent of Camel's breadth | None |
| Azure Service Bus (later) | Official SDK, Camel component | Official SDK | Community / preview SDK |

## Decision

- **Java 21 (LTS)** with **Apache Camel 4** on **Spring Boot 4**.
- Camel components: `jms` with the IBM MQ Jakarta client (registered as `ibmmq`),
  `spring-rabbitmq`, `smb`.
- Integration tests run against the real broker images via Testcontainers. The same
  images are used in `docker-compose.yml` for local development.
- Spring Boot Actuator provides the health endpoint that Kubernetes probes will use.

## Consequences

- Delivery guarantee: across different systems there is no distributed transaction,
  so OMB provides at-least-once delivery. Consumers are transacted (a message is only
  acknowledged after the target accepted it) and duplicates are filtered with an
  idempotent repository. Exactly-once is not promised.
- Ordering is preserved per source queue / share by default (single active consumer).
  Given the expected volume, this does not limit throughput. If volume grows, ordering
  can be scoped to a message key and processing parallelised across keys.
- The IBM MQ developer image is licensed for development only. Production uses the
  customer's licensed queue manager.
- Rust and .NET are not pursued. Re-evaluate only if a supported IBM MQ client or an
  integration framework comparable to Camel becomes relevant.
