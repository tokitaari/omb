-- Runs after every migration. With a separate migration user (spring.flyway.user) that owns the
-- tables, the bridge's own user gets only what it needs: the audit log can be written and read, but
-- not changed or deleted. Without one, ${appUser} is the owner and the grants change nothing.
GRANT SELECT, INSERT, UPDATE, DELETE ON CAMEL_MESSAGEPROCESSED, OMB_ROUTE_STATE, OMB_CONFIG_VERSION, OMB_USER,
    OMB_EXTERNAL_LOGIN TO "${appUser}";
GRANT SELECT, INSERT ON OMB_AUDIT_LOG TO "${appUser}";
-- The bridge deletes old rows of the message history, but it never changes a row.
GRANT SELECT, INSERT, DELETE ON OMB_MESSAGE_EVENT TO "${appUser}";
GRANT USAGE, SELECT ON ALL SEQUENCES IN SCHEMA public TO "${appUser}";
