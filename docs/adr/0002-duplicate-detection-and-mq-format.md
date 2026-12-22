# ADR 0002: Duplicate detection and IBM MQ message format

- Status: Accepted
- Date: 2026-12-09
- Deciders: product owner

## Context

ADR 0001 promises at-least-once delivery. There are no distributed transactions. Thus a crash
after the target accepted a message, but before the bridge acknowledged the source, causes a
redelivery and a duplicate at the target.

A second problem: by default, the IBM MQ JMS client writes an RFH2 header. Applications that use
the native MQI possibly do not understand this header.

## Decision

1. **Duplicate detection with PostgreSQL.** Each route filters messages by the source message id
   (IBM MQ `MsgId`, RabbitMQ `message_id`) with the Camel `JdbcMessageIdRepository`. The bridge
   stores the id after the message is done (non-eager) and before it acknowledges the source.
   Thus a crash cannot mark an undelivered message as processed. The bridge deletes the ids after
   a retention period (default 7 days). On Kubernetes, the customer supplies the database.
2. **IBM MQ targets write `MQSTR` by default.** The destination uses `targetClient=MQ` and text
   messages. Thus the bridge writes no RFH2 header. With `message-format: jms` on an endpoint,
   the bridge keeps the JMS format.

```mermaid
sequenceDiagram
    participant S as Source
    participant B as Bridge route
    participant D as PostgreSQL
    participant T as Target
    S->>B: message with source id
    B->>D: is the id known?
    alt id is known
        D-->>B: yes
        B->>S: acknowledge (duplicate, not sent)
    else id is new
        D-->>B: no
        B->>T: send
        T-->>B: accepted
        Note over B,D: A crash here gives a<br/>duplicate at the target
        B->>D: store the id
        B->>S: acknowledge
    end
```

## Consequences

- PostgreSQL is necessary at runtime. The bridge does not start without it.
- A duplicate is still possible in the short time between the delivery to the target and the
  storage of the id.
- The bridge cannot find duplicates of messages without a source id. It always delivers them.
- With `MQSTR`, the bridge does not send JMS properties and headers to IBM MQ. It writes bodies
  as UTF-8 text. Binary content needs `message-format: jms`.
