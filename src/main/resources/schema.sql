-- Processed source message ids for duplicate detection (Camel JdbcMessageIdRepository layout).
CREATE TABLE IF NOT EXISTS CAMEL_MESSAGEPROCESSED (
    processorName VARCHAR(255) NOT NULL,
    messageId     VARCHAR(100) NOT NULL,
    createdAt     TIMESTAMP,
    PRIMARY KEY (processorName, messageId)
);
CREATE INDEX IF NOT EXISTS camel_messageprocessed_createdat ON CAMEL_MESSAGEPROCESSED (createdAt);
