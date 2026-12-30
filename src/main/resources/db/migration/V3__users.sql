-- Local users that admins add in the web UI. Users of the configuration (omb.ui.users) are not here.
CREATE TABLE OMB_USER (
    username   VARCHAR(64) NOT NULL,
    password   VARCHAR(255) NOT NULL,
    role       VARCHAR(20) NOT NULL,
    blocked    BOOLEAN NOT NULL,
    -- A new random value with each change. A session with an old value ends.
    stamp      VARCHAR(36) NOT NULL,
    changed_at TIMESTAMP WITH TIME ZONE NOT NULL,
    changed_by VARCHAR(255) NOT NULL
);
-- Capital and small letters are not different. The collation makes this the same in each language of the database.
CREATE UNIQUE INDEX omb_user_name ON OMB_USER (LOWER(username COLLATE "C"));

-- The last login of each user of the identity provider, with the roles and groups that the bridge read.
CREATE TABLE OMB_EXTERNAL_LOGIN (
    provider    VARCHAR(100) NOT NULL,
    subject     VARCHAR(255) NOT NULL,
    username    VARCHAR(255) NOT NULL,
    groups_read TEXT[] NOT NULL,
    incomplete  BOOLEAN NOT NULL,
    at          TIMESTAMP WITH TIME ZONE NOT NULL,
    PRIMARY KEY (provider, subject)
);
