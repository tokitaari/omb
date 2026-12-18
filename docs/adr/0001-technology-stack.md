# ADR 0001: Technology stack

- Status: Accepted
- Date: 2026-12-09
- Deciders: product owner

## Context

Open Message Bridge (OMB) moves messages between endpoints of different types. The first release
must connect SMB (Samba) file shares, IBM MQ and RabbitMQ. Azure Service Bus follows later. Users
must be able to configure filters and transformers (YAML/JSON and a web UI are on the backlog).

These requirements control the decision:

- Guaranteed delivery, then message order, then throughput. The expected volume is approximately
  10,000 messages each day. On average, this is much less than one message each second.
- The product is for a customer. Thus each connector needs a client library that has support and
  maintenance.
- The bridge runs on Kubernetes. Local development uses Docker.

## Options considered

| Criterion | Java | .NET | Rust |
|---|---|---|---|
| IBM MQ client | Official (IBM MQ Jakarta client) | Official (IBMMQDotnetClient) | Community bindings to the C client only, no IBM support |
| RabbitMQ client | Official | Official | Community (lapin) |
| SMB client on Linux | smbj, used by Apache Camel `smb` | Community libraries only | Community / libsmbclient bindings |
| Integration framework | Apache Camel: filters, transformers, redelivery, idempotency, 300+ components | No equivalent of Camel's range | None |
| Azure Service Bus (later) | Official SDK, Camel component | Official SDK | Community / preview SDK |

## Decision

- **Java 21 (LTS)** with **Apache Camel 4** on **Spring Boot 4**.
- Camel components: `jms` with the IBM MQ Jakarta client (registered as `ibmmq`),
  `spring-rabbitmq`, `smb`.
- Integration tests use the real broker images through Testcontainers. `docker-compose.yml`
  uses the same images for local development.
- Spring Boot Actuator supplies the health endpoint for the Kubernetes probes.

## Consequences

- Delivery guarantee: there is no distributed transaction across different systems. Thus OMB
  gives at-least-once delivery. The consumers are transacted: the bridge acknowledges a message
  only after the target accepted it. An idempotent repository removes duplicates. OMB does not
  promise exactly-once delivery.
- By default, the bridge keeps the order for each source queue or share (one active consumer).
  At the expected volume, this does not limit the throughput. If the volume increases, the
  order can apply to each message key. Then the bridge can process different keys in parallel.
- The license of the IBM MQ developer image is for development only. Production uses the licensed
  queue manager of the customer.
- We do not continue with Rust and .NET. Examine them again only if a supported IBM MQ client
  or an integration framework similar to Camel becomes available.
