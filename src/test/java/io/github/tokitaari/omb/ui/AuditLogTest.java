package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Every audit entry is also written as one log line of logger {@code omb.audit}, with the fields
 * as key-value pairs for structured logging. See docs/testing/test-catalog.md (T-152).
 */
class AuditLogTest {

    private final Logger logger = (Logger) LoggerFactory.getLogger("omb.audit");
    private final ListAppender<ILoggingEvent> lines = new ListAppender<>();

    @BeforeEach
    void capture() {
        lines.start();
        logger.addAppender(lines);
    }

    @AfterEach
    void release() {
        logger.detachAppender(lines);
    }

    @Test
    void eachEntryIsAlsoALogLine() {
        AuditLog auditLog = new AuditLog(mock(JdbcTemplate.class));
        auditLog.record("olga", "dead-letter.resend", "orders", "ID:42", true, null);
        auditLog.record("eve", "login", null, null, false, "Bad credentials (from 203.0.113.5)");

        assertThat(lines.list).extracting(ILoggingEvent::getFormattedMessage).containsExactly(
                "olga dead-letter.resend ok route=orders target=ID:42",
                "eve login failed: Bad credentials (from 203.0.113.5)");
        assertThat(lines.list.get(0).getKeyValuePairs()).extracting(kv -> kv.key + "=" + kv.value).containsExactly(
                "omb.audit.user=olga", "omb.audit.action=dead-letter.resend", "omb.audit.outcome=ok",
                "omb.audit.route=orders", "omb.audit.target=ID:42");
        assertThat(lines.list).allSatisfy(e -> assertThat(e.getLevel().toString()).isEqualTo("INFO"));
    }
}
