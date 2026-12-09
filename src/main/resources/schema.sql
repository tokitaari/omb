-- Processed source message ids for duplicate detection (Camel JdbcMessageIdRepository layout).
CREATE TABLE IF NOT EXISTS CAMEL_MESSAGEPROCESSED (
    processorName VARCHAR(255) NOT NULL,
    messageId     VARCHAR(100) NOT NULL,
    createdAt     TIMESTAMP,
    PRIMARY KEY (processorName, messageId)
);
CREATE INDEX IF NOT EXISTS camel_messageprocessed_createdat ON CAMEL_MESSAGEPROCESSED (createdAt);

-- Routes an operator stopped in the web UI; they stay stopped across restarts until started again.
CREATE TABLE IF NOT EXISTS OMB_ROUTE_STATE (
    route_id   VARCHAR(100) PRIMARY KEY,
    stopped    BOOLEAN NOT NULL,
    changed_at TIMESTAMP WITH TIME ZONE NOT NULL,
    changed_by VARCHAR(255)
);

-- Every login and every change made in the web UI.
CREATE TABLE IF NOT EXISTS OMB_AUDIT_LOG (
    id       BIGSERIAL PRIMARY KEY,
    at       TIMESTAMP WITH TIME ZONE NOT NULL,
    username VARCHAR(255) NOT NULL,
    action   VARCHAR(50) NOT NULL,
    route_id VARCHAR(100),
    target   VARCHAR(255),
    outcome  VARCHAR(20) NOT NULL,
    detail   VARCHAR(1000)
);
CREATE INDEX IF NOT EXISTS omb_audit_log_at ON OMB_AUDIT_LOG (at);

-- Route configuration versions (omb.config.source=database); exactly one is active.
CREATE TABLE IF NOT EXISTS OMB_CONFIG_VERSION (
    version    BIGSERIAL PRIMARY KEY,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL,
    created_by VARCHAR(255) NOT NULL,
    comment    VARCHAR(1000),
    content    TEXT NOT NULL,
    diff       TEXT,
    active     BOOLEAN NOT NULL
);
CREATE UNIQUE INDEX IF NOT EXISTS omb_config_version_one_active ON OMB_CONFIG_VERSION (active) WHERE active;
