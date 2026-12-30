package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.tokitaari.omb.history.MessageEvent;
import io.github.tokitaari.omb.history.MessageHistorySearch;
import io.github.tokitaari.omb.history.MessageHistorySearch.Message;
import io.github.tokitaari.omb.history.MessageHistorySearch.Query;
import io.github.tokitaari.omb.history.MessageHistorySearch.Result;
import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.ui.ExtendedModelMap;

/**
 * The page "Message history": filters, pages, the records of one message, the CSV file, the role
 * and the audit log. See docs/testing/test-catalog.md (T-375 to T-379).
 */
@SpringBootTest
@AutoConfigureMockMvc
class MessageHistoryPageIT {

    private static final String DAY = "2026-03-01T";
    private static final Instant FROM = Instant.parse(DAY + "00:00:00Z");
    private static final Instant TO = Instant.parse("2026-03-02T00:00:00Z");
    private static final String RANGE = "from=2026-03-01T00:00&to=2026-03-02T00:00";

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcTemplate jdbc;

    @Autowired
    MessageHistorySearch search;

    @Autowired
    AuditLog auditLog;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeEach
    void records() {
        jdbc.update("DELETE FROM OMB_MESSAGE_EVENT");
        // Delivered by route page-a, then read by route page-b with the same id.
        add("10:00:00", "p1", "page-a", "received", "ID:414D51aa", null, "ORDER-1", null, null);
        add("10:00:01", "p1", "page-a", "delivered", "ID:414D51aa", "hop-1", "ORDER-1", null, null);
        add("10:00:02", "p2", "page-b", "received", "hop-1", null, null, null, null);
        // A dead letter that a user resent. The bridge read it again with the new id.
        add("11:00:00", "p3", "page-a", "received", "file:100%_done.txt:1:5", null, null, null, null);
        add("11:00:01", "p3", "page-a", "dead-lettered", "file:100%_done.txt:1:5", null, null, "dl-3", null);
        add("12:00:00", "p3", "page-a", "resent", "file:100%_done.txt:1:5", "again-3", null, "dl-3", "olga");
        add("12:00:01", "p4", "page-a", "received", "again-3", null, null, null, null);
        add("12:00:02", "p4", "page-a", "filtered", "again-3", null, null, null, null);
        // Its first records are missing.
        add("13:00:00", "dead-letter:dl-9", "page-gone", "deleted", null, null, null, "dl-9", "olga");
        add("14:00:00", "p5", "page-a", "received", "<b>x</b>", null, "=1+1", null, null);
        add("14:00:01", "p5", "page-a", "duplicate", "<b>x</b>", null, "=1+1", null, null);
    }

    private void add(String time, String processingId, String route, String event, String id, String targetId,
            String correlationId, String deadLetterId, String username) {
        jdbc.update("INSERT INTO OMB_MESSAGE_EVENT (at, processing_id, route_id, event, message_id, target_message_id,"
                        + " correlation_id, source, target, attempts, dead_letter_id, username)"
                        + " VALUES (?, ?, ?, ?, ?, ?, ?, 'ibmmq:IN', ?, ?, ?, ?)",
                Timestamp.from(Instant.parse(DAY + time + "Z")), processingId, route, event, id, targetId, correlationId,
                event.equals("delivered") ? "rabbitmq:OUT" : null, event.equals("delivered") ? 1 : null, deadLetterId, username);
    }

    private List<String> find(String route, String text, Result... results) {
        return search.find(new Query(route, FROM, TO, text, Set.of(results)), null, 100).stream()
                .map(m -> m.received().processingId()).toList();
    }

    private MockHttpServletResponse open(String address) throws Exception {
        return mvc.perform(get(address).with(user("olga").roles("OPERATOR"))).andReturn().getResponse();
    }

    // T-375 The filters for route, time, text and result
    @Test
    void filters() {
        assertThat(find(null, null)).containsExactly("p5", "dead-letter:dl-9", "p4", "p3", "p2", "p1");
        assertThat(find("page-a", null)).containsExactly("p5", "p4", "p3", "p1");
        assertThat(find(null, "id:414d51")).containsExactly("p1");
        assertThat(find(null, "hop-1")).containsExactly("p2", "p1");
        assertThat(find(null, "order-1")).containsExactly("p1");
        assertThat(find(null, "dl-9")).containsExactly("dead-letter:dl-9");
        // The characters % and _ are part of a name.
        assertThat(find(null, "100%_d")).containsExactly("p3");
        assertThat(find(null, "1%d")).isEmpty();
        assertThat(find(null, "\\")).isEmpty();
        assertThat(find(null, null, Result.DELIVERED)).containsExactly("p1");
        assertThat(find(null, null, Result.NONE)).containsExactly("p2");
        assertThat(find(null, null, Result.DEAD_LETTERED)).containsExactly("dead-letter:dl-9", "p3");
        assertThat(find(null, null, Result.FILTERED, Result.DUPLICATE)).containsExactly("p5", "p4");
        // Only the resend is in this time range, but the result comes from all records.
        List<Message> resent = search.find(new Query(null, Instant.parse(DAY + "12:00:00Z"),
                Instant.parse(DAY + "12:00:01Z"), null, Set.of()), null, 100);
        assertThat(resent).singleElement().satisfies(m -> {
            assertThat(m.result()).isEqualTo(Result.DEAD_LETTERED);
            assertThat(m.action().username()).isEqualTo("olga");
        });
        assertThat(search.routes()).containsExactly("page-a", "page-b", "page-gone");
    }

    // T-375 The page shows the messages and keeps the filters
    @Test
    void searchPage() throws Exception {
        String page = open("/history?route=page-a&text=x&result=duplicate&" + RANGE).getContentAsString();
        assertThat(page).contains("&lt;b&gt;x&lt;/b&gt;", "1</span>", "value=\"2026-03-01T00:00\"", "Duplicate",
                        "<option value=\"page-a\" selected=\"selected\">", "page-gone").doesNotContain("<b>x</b>", "ID:414D51aa");
        assertThat(page).containsPattern("value=\"duplicate\"\\s+checked").doesNotContainPattern("value=\"filtered\"\\s+checked");
        // Without a time, the page shows the last 24 hours.
        assertThat(open("/history").getContentAsString()).contains("No messages.");

        for (String wrong : List.of("from=yesterday", "from=2026-03-02T00:00&to=2026-03-01T00:00", "result=lost",
                "route=a'b", "before=x", "from=%2B99999-01-01T00:00", "text=" + "x".repeat(501))) {
            MockHttpServletResponse response = open("/history?" + wrong);
            assertThat(response.getStatus()).as(wrong).isEqualTo(400);
            assertThat(response.getContentAsString()).as(wrong).contains("flash error");
        }
    }

    // T-375 A search for a later record shows the time of the receipt
    @Test
    void receiptTime() throws Exception {
        assertThat(open("/history/export?route=page-a&text=hop-1&" + RANGE).getContentAsString())
                .contains("2026-03-01 10:00:00.000,page-a,ID:414D51aa,ORDER-1,ibmmq:IN,,delivered,2026-03-01 10:00:01.000,");
        assertThat(open("/history?route=page-a&text=hop-1&" + RANGE).getContentAsString())
                .contains("2026-03-01 10:00:00<").doesNotContain("2026-03-01 10:00:01<");
        // The receipt of this message has no record, so the file has no time for it.
        assertThat(open("/history/export?route=page-gone&" + RANGE).getContentAsString())
                .contains("\r\n,page-gone,,,ibmmq:IN,,dead-lettered,");
    }

    // T-375 Dead letters with the same file name in two routes stay separate
    @Test
    void sameDeadLetterInTwoRoutes() throws Exception {
        add("15:00:00", "dead-letter:report.csv", "page-x", "deleted", null, null, null, "report.csv", "olga");
        add("15:00:01", "dead-letter:report.csv", "page-y", "resent", null, null, null, "report.csv", "otto");

        List<Message> found = search.find(new Query(null, FROM, TO, "report.csv", Set.of(Result.DEAD_LETTERED)), null, 10);

        assertThat(found).extracting(m -> m.received().routeId() + " " + m.action().username())
                .containsExactly("page-y otto", "page-x olga");
        assertThat(open("/history/message?route=page-x&id=dead-letter:report.csv").getContentAsString())
                .contains("deleted").doesNotContain("otto");
    }

    // T-375 A character that PostgreSQL does not accept
    @Test
    void nulCharacter() throws Exception {
        for (String address : List.of("/history", "/history/export")) {
            MockHttpServletResponse response = mvc.perform(get(address).param("text", "order\0-1").param("from", "2026-03-01T00:00")
                    .param("to", "2026-03-02T00:00").with(user("olga").roles("OPERATOR"))).andReturn().getResponse();
            assertThat(response.getStatus()).isEqualTo(200);
            assertThat(response.getContentAsString()).contains("ID:414D51aa");
        }
        assertThat(mvc.perform(get("/history/message").param("route", "page-a").param("id", "p\0")
                .with(user("olga").roles("OPERATOR"))).andReturn().getResponse().getStatus()).isEqualTo(404);
    }

    // T-376 Each message is on exactly one page, also when many messages have the same time
    @Test
    void pages() throws Exception {
        jdbc.update("INSERT INTO OMB_MESSAGE_EVENT (at, processing_id, route_id, event, message_id)"
                + " SELECT ?, 'n' || n, 'page-many', 'received', 'many-' || n || '.' FROM generate_series(1, 250) n",
                Timestamp.from(FROM));
        List<String> ids = new ArrayList<>();
        String address = "/history?route=page-many&result=none&result=filtered&" + RANGE;
        int pages = 0;
        while (address != null) {
            String page = open(address).getContentAsString();
            assertThat(page).contains("250</span>");
            Matcher id = Pattern.compile(">(many-[0-9]+\\.)<").matcher(page);
            while (id.find()) {
                ids.add(id.group(1));
            }
            Matcher older = Pattern.compile("href=\"([^\"]+)\">Older").matcher(page);
            address = older.find() ? java.net.URLDecoder.decode(older.group(1).replace("&amp;", "&"), "UTF-8") : null;
            pages++;
        }
        assertThat(pages).isEqualTo(3);
        assertThat(ids).hasSize(250).doesNotHaveDuplicates();
    }

    // T-377 All records of one message, and the messages with the same id
    @Test
    void oneMessage() throws Exception {
        String page = open("/history/message?route=page-a&id=p3").getContentAsString();
        assertThat(page).containsSubsequence("received", "dead-lettered", "resent", "olga", "Messages with the same ID", "again-3");
        assertThat(search.related("page-a", "p1", 10)).extracting(m -> m.received().processingId()).containsExactly("p2");
        assertThat(search.related("page-b", "p2", 10)).extracting(m -> m.received().processingId()).containsExactly("p1");
        assertThat(search.related("page-a", "p4", 10)).extracting(m -> m.received().processingId()).containsExactly("p3");
        assertThat(open("/history/message?route=page-b&id=p2").getContentAsString()).contains("There is no record of a result.");
        assertThat(open("/history/message?route=page-a&id=missing").getStatus()).isEqualTo(404);
    }

    // T-377 A search that takes too long gives a message, and the records stay visible
    @Test
    void slowDatabase() {
        MessageEvent event = search.events("page-b", "p2").get(0);
        MessageHistorySearch slow = mock(MessageHistorySearch.class);
        when(slow.events("page-b", "p2")).thenReturn(List.of(event));
        when(slow.related("page-b", "p2", HistoryController.RELATED)).thenThrow(new QueryTimeoutException("slow"));
        when(slow.events("page-b", "p3")).thenThrow(new QueryTimeoutException("slow"));
        HistoryController controller = new HistoryController(slow, null, null, auditLog);
        ExtendedModelMap model = new ExtendedModelMap();

        assertThat(controller.message("page-b", "p2", model, () -> "olga")).isEqualTo("history-message");
        assertThat(model).containsEntry("events", List.of(event)).containsEntry("relatedFailed", true);
        assertThatThrownBy(() -> controller.message("page-b", "p3", model, () -> "olga"))
                .hasMessageContaining("503").hasMessageContaining("took too long");
    }

    // T-378 The CSV file has the same messages, and no cell is a formula
    @Test
    void export() throws Exception {
        MockHttpServletResponse response = open("/history/export?route=page-a&" + RANGE);
        assertThat(response.getContentType()).startsWith("text/csv");
        assertThat(response.getHeader("Content-Disposition")).contains("attachment", "message-history-page-a.csv");
        assertThat(response.getContentAsString()).startsWith("\uFEFFreceived_utc,route,message_id,");
        String[] lines = response.getContentAsString().split("\r\n");
        assertThat(lines).hasSize(5);
        assertThat(lines[1]).isEqualTo("2026-03-01 14:00:00.000,page-a,<b>x</b>,'=1+1,ibmmq:IN,,duplicate,"
                + "2026-03-01 14:00:01.000,,,,,,,,");
        assertThat(lines[3]).endsWith(",dead-lettered,2026-03-01 11:00:01.000,,,,,dl-3,resent,2026-03-01 12:00:00.000,olga");
        assertThat(HistoryController.cell("a\"b,c")).isEqualTo("\"a\"\"b,c\"");
        assertThat(open("/history/export?from=x").getStatus()).isEqualTo(400);
    }

    // T-378 A file with too many messages says so in its name
    @Test
    void largeExport() throws Exception {
        jdbc.update("INSERT INTO OMB_MESSAGE_EVENT (at, processing_id, route_id, event, message_id)"
                + " SELECT ?::timestamptz + n * interval '1 millisecond', 'l' || n, 'page-large', 'received', 'large-' || n"
                + " FROM generate_series(1, ?) n", Timestamp.from(FROM), HistoryController.EXPORT_LIMIT + 1);
        jdbc.execute("ANALYZE OMB_MESSAGE_EVENT");
        assertThat(open("/history?route=page-large&" + RANGE).getContentAsString()).contains("There are more than");

        MockHttpServletResponse response = open("/history/export?route=page-large&" + RANGE);

        assertThat(response.getHeader("Content-Disposition")).contains("message-history-page-large-incomplete.csv");
        List<String> lines = response.getContentAsString().lines().toList();
        assertThat(lines).hasSize(HistoryController.EXPORT_LIMIT + 1).doesNotHaveDuplicates();
        // The oldest message is missing.
        assertThat(lines.get(lines.size() - 1)).contains(",large-2,");
    }

    // T-379 The role operator is necessary, and the audit log has each search, view and export
    @Test
    void roleAndAuditLog() throws Exception {
        jdbc.update("DELETE FROM OMB_AUDIT_LOG WHERE action LIKE 'history.%'");
        for (String address : List.of("/history", "/history/message?route=page-a&id=p1", "/history/export")) {
            mvc.perform(get(address)).andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/login"));
            mvc.perform(get(address).with(user("vera").roles("VIEWER"))).andExpect(status().isForbidden());
        }
        assertThat(open("/").getContentAsString()).contains("href=\"/history\"");
        assertThat(mvc.perform(get("/").with(user("vera").roles("VIEWER"))).andReturn().getResponse().getContentAsString())
                .doesNotContain("/history");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM OMB_AUDIT_LOG WHERE action LIKE 'history.%'", Integer.class))
                .isZero();

        open("/history?route=page-a&text=order-1&result=delivered&" + RANGE);
        open("/history/message?route=page-a&id=p1");
        open("/history/export?" + RANGE);

        assertThat(jdbc.queryForList("SELECT username || ' ' || action || ' ' || COALESCE(route_id, '-') || ' '"
                + " || COALESCE(target, '-') || ' ' || COALESCE(detail, '-') FROM OMB_AUDIT_LOG"
                + " WHERE action LIKE 'history.%' ORDER BY id", String.class)).containsExactly(
                "olga history.search page-a - from 2026-03-01T00:00:00Z to 2026-03-02T00:00:00Z, results delivered,"
                        + " text 'order-1': 1 messages shown",
                "olga history.view page-a ID:414D51aa -",
                "olga history.export - - from 2026-03-01T00:00:00Z to 2026-03-02T00:00:00Z: 6 messages");
    }
}
