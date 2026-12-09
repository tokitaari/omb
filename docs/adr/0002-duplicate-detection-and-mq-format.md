# ADR 0002: Duplicate detection and IBM MQ message format

- Status: Accepted
- Date: 2026-12-09
- Deciders: Nils (product owner)

## Context

ADR 0001 promises at-least-once delivery. Without distributed transactions, a crash after the
target accepted a message but before the source was acknowledged leads to redelivery and a
duplicate at the target. Separately, the IBM MQ JMS client writes an RFH2 header by default, which
applications using the native MQI may not understand.

## Decision

1. **Duplicate detection with PostgreSQL.** Each route filters messages by source message id
   (IBM MQ `MsgId`, RabbitMQ `message_id`) with Camel's `JdbcMessageIdRepository`. The id is stored
   after the message is done (non-eager) and before the source is acknowledged, so a crash can never
   mark an undelivered message as processed. Ids are deleted after a retention period (default 7 days).
   On Kubernetes the customer provides the database.
2. **IBM MQ targets write `MQSTR` by default.** The destination uses `targetClient=MQ` and text
   messages, so no RFH2 header is written. `message-format: jms` per endpoint keeps the JMS format.

## Consequences

- PostgreSQL becomes a runtime dependency; the bridge does not start without it.
- A duplicate is still possible in the narrow window between target delivery and storing the id.
- Messages without a source id cannot be de-duplicated; they are always delivered.
- With `MQSTR`, JMS properties and headers are not transported to IBM MQ. Bodies are written as
  UTF-8 text; binary payloads need `message-format: jms`.
