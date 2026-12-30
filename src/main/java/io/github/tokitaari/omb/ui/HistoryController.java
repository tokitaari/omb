package io.github.tokitaari.omb.ui;

import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.security.Principal;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import io.github.tokitaari.omb.config.ActiveConfiguration;
import io.github.tokitaari.omb.config.ConfigCodec;
import io.github.tokitaari.omb.history.MessageEvent;
import io.github.tokitaari.omb.history.MessageHistoryProperties;
import io.github.tokitaari.omb.history.MessageHistorySearch;
import io.github.tokitaari.omb.history.MessageHistorySearch.Cursor;
import io.github.tokitaari.omb.history.MessageHistorySearch.Message;
import io.github.tokitaari.omb.history.MessageHistorySearch.Query;
import io.github.tokitaari.omb.history.MessageHistorySearch.Result;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;

/**
 * The page "Message history" for forensic requests: search, all records of one message, and a CSV
 * file. File names can contain personal data. Thus the audit log records each use.
 */
@Controller
public class HistoryController {

    static final int PAGE_SIZE = 100;
    static final int RELATED = 50;
    /** The maximum number of lines in one CSV file. */
    static final int EXPORT_LIMIT = 100_000;
    private static final int EXPORT_BATCH = 1_000;
    private static final int MAX_TEXT = 500;

    private static final DateTimeFormatter FIELD = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss");
    private static final DateTimeFormatter CSV_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS")
            .withZone(ZoneOffset.UTC);

    /** The values of the search form, as the user wrote them. */
    public record Form(String route, String from, String to, String text, Set<Result> results) {
    }

    /** The address of the page contains a value that the page cannot use. */
    private static final class InvalidSearch extends Exception {
        InvalidSearch(String message) {
            super(message);
        }
    }

    private final MessageHistorySearch history;
    private final MessageHistoryProperties properties;
    private final ActiveConfiguration configuration;
    private final AuditLog auditLog;

    public HistoryController(MessageHistorySearch history, MessageHistoryProperties properties,
            ActiveConfiguration configuration, AuditLog auditLog) {
        this.history = history;
        this.properties = properties;
        this.configuration = configuration;
        this.auditLog = auditLog;
    }

    @GetMapping("/history")
    String search(@RequestParam(defaultValue = "") String route, @RequestParam(required = false) String from,
            @RequestParam(defaultValue = "") String to, @RequestParam(defaultValue = "") String text,
            @RequestParam(defaultValue = "") List<String> result, @RequestParam(required = false) String before,
            Model model, Principal user, HttpServletResponse response) {
        Instant now = Instant.now();
        String start = from == null ? field(now.minus(Duration.ofHours(24))) : from;
        model.addAttribute("results", Result.values());
        model.addAttribute("enabled", properties.enabled());
        model.addAttribute("retention", ConfigCodec.duration(properties.retention()));
        model.addAttribute("exportLimit", EXPORT_LIMIT);
        model.addAttribute("form", new Form(route, start, to, text, Set.of()));
        model.addAttribute("routes", List.of());
        try {
            Set<Result> results = results(result);
            model.addAttribute("form", new Form(route, start, to, text, results));
            model.addAttribute("routes", routes());
            Query query = query(route, start, to, text, results, now);
            Cursor after = cursor(before);
            List<Message> found = history.find(query, after, PAGE_SIZE + 1);
            boolean more = found.size() > PAGE_SIZE;
            List<Message> shown = more ? found.subList(0, PAGE_SIZE) : found;
            // More than the limit of the export is not interesting, so the count stops there.
            int count = after == null && !more ? shown.size() : history.count(query, EXPORT_LIMIT + 1);
            auditLog.record(user.getName(), "history.search", query.routeId(), null, true,
                    describe(query) + ": " + shown.size() + " messages shown");
            model.addAttribute("messages", shown);
            model.addAttribute("count", count);
            model.addAttribute("next", more ? cursor(shown.get(shown.size() - 1).position()) : null);
            model.addAttribute("later", after != null);
        } catch (InvalidSearch e) {
            response.setStatus(HttpStatus.BAD_REQUEST.value());
            model.addAttribute("error", e.getMessage());
        } catch (QueryTimeoutException e) {
            response.setStatus(HttpStatus.SERVICE_UNAVAILABLE.value());
            model.addAttribute("error", "The search took too long. Select a route or a shorter time range.");
        }
        return "history";
    }

    @GetMapping("/history/message")
    String message(@RequestParam String route, @RequestParam String id, Model model, Principal user) {
        List<MessageEvent> events;
        try {
            events = id.indexOf('\0') >= 0 || route.indexOf('\0') >= 0 ? List.of() : history.events(route, id);
        } catch (QueryTimeoutException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "The search took too long. Open the page again.");
        }
        if (events.isEmpty()) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "no records with this id");
        }
        MessageEvent first = events.get(0);
        auditLog.record(user.getName(), "history.view", first.routeId(), first.messageId(), true, null);
        model.addAttribute("first", first);
        model.addAttribute("events", events);
        try {
            model.addAttribute("related", history.related(route, id, RELATED));
        } catch (QueryTimeoutException e) {
            model.addAttribute("related", List.of());
            model.addAttribute("relatedFailed", true);
        }
        return "history-message";
    }

    /** One line for each message. The times are in UTC. */
    @GetMapping("/history/export")
    void export(@RequestParam(defaultValue = "") String route, @RequestParam(defaultValue = "") String from,
            @RequestParam(defaultValue = "") String to, @RequestParam(defaultValue = "") String text,
            @RequestParam(defaultValue = "") List<String> result, Principal user, HttpServletResponse response)
            throws IOException {
        Query query;
        int count;
        try {
            query = query(route, from, to, text, results(result), Instant.now());
            count = history.count(query, EXPORT_LIMIT + 1);
        } catch (InvalidSearch e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        } catch (QueryTimeoutException e) {
            throw new ResponseStatusException(HttpStatus.SERVICE_UNAVAILABLE,
                    "The search took too long. Select a route or a shorter time range.");
        }
        boolean incomplete = count > EXPORT_LIMIT;
        auditLog.record(user.getName(), "history.export", query.routeId(), null, true, describe(query) + ": "
                + Math.min(count, EXPORT_LIMIT) + " messages" + (incomplete ? ", incomplete" : ""));
        response.setContentType("text/csv");
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader("X-Content-Type-Options", "nosniff");
        // Someone who gets only the file must see that it does not contain all messages.
        response.setHeader(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                .filename("message-history" + (query.routeId() == null ? "" : "-" + query.routeId())
                        + (incomplete ? "-incomplete" : "") + ".csv").build().toString());
        Writer out = response.getWriter();
        // Excel recognizes UTF-8 only with this mark.
        out.write('\uFEFF');
        out.write("received_utc,route,message_id,correlation_id,source,size_bytes,result,result_utc,target,"
                + "target_message_id,attempts,error,dead_letter_id,dead_letter_action,action_utc,action_user\r\n");
        Cursor after = null;
        int left = EXPORT_LIMIT;
        // Many short queries: a slow download must not keep a database connection.
        while (left > 0) {
            int limit = Math.min(left, EXPORT_BATCH);
            List<Message> batch = history.find(query, after, limit);
            for (Message message : batch) {
                out.write(csv(message));
            }
            if (batch.size() < limit) {
                break;
            }
            left -= limit;
            after = batch.get(limit - 1).position();
        }
    }

    /** The routes of the configuration, and deleted routes while they have records. */
    private Set<String> routes() {
        Set<String> routes = new TreeSet<>(history.routes());
        configuration.get().routes().forEach(route -> routes.add(route.id()));
        return routes;
    }

    private static Set<Result> results(List<String> values) throws InvalidSearch {
        Set<Result> results = EnumSet.noneOf(Result.class);
        for (String value : values) {
            try {
                results.add(Result.of(value));
            } catch (IllegalArgumentException e) {
                throw new InvalidSearch("This result does not exist.");
            }
        }
        return results;
    }

    private static Query query(String route, String from, String to, String text, Set<Result> results, Instant now)
            throws InvalidSearch {
        if (!route.isEmpty() && !route.matches("[A-Za-z0-9._-]{1,100}")) {
            throw new InvalidSearch("This route name is not valid.");
        }
        Instant start = time(from, Instant.EPOCH);
        Instant end = time(to, now);
        if (!start.isBefore(end)) {
            throw new InvalidSearch("The start time must be before the end time.");
        }
        // PostgreSQL does not accept this character.
        String part = text.replace("\u0000", "").strip();
        if (part.length() > MAX_TEXT) {
            throw new InvalidSearch("The search text has a maximum of " + MAX_TEXT + " characters.");
        }
        return new Query(route.isEmpty() ? null : route, start, end, part.isEmpty() ? null : part, results);
    }

    private static Instant time(String value, Instant empty) throws InvalidSearch {
        if (value.isBlank()) {
            return empty;
        }
        try {
            LocalDateTime time = LocalDateTime.parse(value.strip());
            // PostgreSQL has a smaller range of years than Java.
            if (time.getYear() < 1970 || time.getYear() > 9999) {
                throw new InvalidSearch("The year of a time must be between 1970 and 9999.");
            }
            return time.toInstant(ZoneOffset.UTC);
        } catch (DateTimeParseException e) {
            throw new InvalidSearch("Write a time as in this example: 2026-12-30T14:05.");
        }
    }

    private static String field(Instant time) {
        return FIELD.format(LocalDateTime.ofInstant(time.truncatedTo(ChronoUnit.MINUTES), ZoneOffset.UTC));
    }

    private static Cursor cursor(String value) throws InvalidSearch {
        if (value == null || value.isEmpty()) {
            return null;
        }
        if (!value.matches("[0-9]{1,17}-[0-9]{1,18}")) {
            throw new InvalidSearch("This page address is not valid. Start the search again.");
        }
        String[] parts = value.split("-");
        return new Cursor(Instant.EPOCH.plus(Long.parseLong(parts[0]), ChronoUnit.MICROS), Long.parseLong(parts[1]));
    }

    private static String cursor(Cursor cursor) {
        return ChronoUnit.MICROS.between(Instant.EPOCH, cursor.at()) + "-" + cursor.id();
    }

    private static String describe(Query query) {
        return "from " + query.from().truncatedTo(ChronoUnit.SECONDS) + " to " + query.to().truncatedTo(ChronoUnit.SECONDS)
                + (query.results().isEmpty() ? "" : ", results "
                        + query.results().stream().map(Result::value).collect(Collectors.joining(" ")))
                + (query.text() == null ? "" : ", text '" + query.text() + "'");
    }

    private static String csv(Message message) {
        MessageEvent received = message.received();
        MessageEvent outcome = message.outcome();
        MessageEvent action = message.action();
        // The receipt has no record if the write failed. Another time must not look like the receipt.
        Object[] cells = {received.type() == MessageEvent.Type.RECEIVED ? time(received) : null, received.routeId(), received.messageId(), received.correlationId(),
                received.source(), received.sizeBytes(), message.result().value(), time(outcome),
                outcome == null ? null : outcome.target(), outcome == null ? null : outcome.targetMessageId(),
                outcome == null ? null : outcome.attempts(), outcome == null ? null : outcome.error(),
                outcome != null && outcome.deadLetterId() != null ? outcome.deadLetterId()
                        : action == null ? null : action.deadLetterId(),
                action == null ? null : action.type().value(), time(action), action == null ? null : action.username()};
        StringBuilder line = new StringBuilder();
        for (int i = 0; i < cells.length; i++) {
            line.append(i == 0 ? "" : ",").append(cell(cells[i]));
        }
        return line.append("\r\n").toString();
    }

    private static String time(MessageEvent event) {
        return event == null ? null : CSV_TIME.format(event.at());
    }

    /**
     * Ids and file names come from other systems. A spreadsheet runs a cell that starts with one of
     * these characters as a formula. The apostrophe prevents this.
     */
    static String cell(Object value) {
        if (value == null) {
            return "";
        }
        String text = value.toString();
        if (!text.isEmpty() && "=+-@\t\r\n".indexOf(text.charAt(0)) >= 0) {
            text = "'" + text;
        }
        return text.matches("(?s).*[\",\r\n].*") ? "\"" + text.replace("\"", "\"\"") + "\"" : text;
    }
}
