-- Message history for forensic requests: what occurred to each message, without its content.
-- The bridge only inserts rows and deletes old rows. It never changes a row. All rows of one
-- message have the same processing_id.
CREATE TABLE OMB_MESSAGE_EVENT (
    id                BIGSERIAL PRIMARY KEY,
    at                TIMESTAMP WITH TIME ZONE NOT NULL,
    processing_id     VARCHAR(100) NOT NULL,
    route_id          VARCHAR(100) NOT NULL,
    event             VARCHAR(30) NOT NULL,
    message_id        VARCHAR(500),
    target_message_id VARCHAR(500),
    correlation_id    VARCHAR(500),
    source            VARCHAR(500),
    target            VARCHAR(500),
    size_bytes        BIGINT,
    attempts          INTEGER,
    error             VARCHAR(255),
    dead_letter_id    VARCHAR(255),
    username          VARCHAR(255)
);
CREATE INDEX omb_message_event_route ON OMB_MESSAGE_EVENT (route_id, at);
CREATE INDEX omb_message_event_at ON OMB_MESSAGE_EVENT (at);
CREATE INDEX omb_message_event_processing ON OMB_MESSAGE_EVENT (processing_id);
CREATE INDEX omb_message_event_message ON OMB_MESSAGE_EVENT (message_id);
CREATE INDEX omb_message_event_target ON OMB_MESSAGE_EVENT (target_message_id) WHERE target_message_id IS NOT NULL;
CREATE INDEX omb_message_event_correlation ON OMB_MESSAGE_EVENT (correlation_id) WHERE correlation_id IS NOT NULL;
CREATE INDEX omb_message_event_dead_letter ON OMB_MESSAGE_EVENT (dead_letter_id) WHERE dead_letter_id IS NOT NULL;
