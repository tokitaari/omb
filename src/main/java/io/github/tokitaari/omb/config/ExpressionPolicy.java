package io.github.tokitaari.omb.config;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Limits the Camel Simple expressions of routes (filter, transform, SMB file name) to message data.
 *
 * <p>Simple can also read environment variables, system properties and Spring properties. It can
 * call beans and run methods through reflection ({@code ${env:RABBITMQ_PASSWORD}},
 * {@code ${body.getClass().forName(...)}}). Thus a person who can edit routes can read each secret
 * of the pod or run code. This allow-list keeps only what routes need: the body, headers, dates,
 * ids and some string methods.
 */
public final class ExpressionPolicy {

    /** String methods that can follow the body or a header. */
    static final List<String> METHODS = List.of("substring", "toUpperCase", "toLowerCase", "trim", "strip",
            "replace", "length", "startsWith", "endsWith", "contains", "indexOf", "isEmpty", "isBlank", "equals",
            "equalsIgnoreCase", "toString");
    static final String METHODS_TEXT = String.join(", ", METHODS);
    private static final Set<String> METHOD_SET = Set.copyOf(METHODS);

    private static final Set<String> PLAIN = Set.of("body", "in.body", "bodyAs(String)", "headers", "in.headers",
            "messageId", "id", "exchangeId", "routeId", "uuid", "messageTimestamp");

    /** header.name, in.headers.name or header[name], followed by an optional chain. */
    private static final Pattern HEADER = Pattern.compile("(?:in\\.)?headers?(?:\\.([A-Za-z0-9_-]+)|\\[([A-Za-z0-9_.-]+)])(.*)");
    private static final Pattern BODY = Pattern.compile("(?:in\\.)?body(\\..*)");
    /** date:command:pattern; the command names the clock or a header, the pattern is literal. */
    private static final Pattern DATE = Pattern.compile(
            "date(?:-with-timezone)?:(now|exchangeCreated|messageTimestamp|(?:in\\.)?header\\.[A-Za-z0-9_-]+)([+-][0-9]+[smhd])?:.*");
    /** One step of a method chain: .name or .name(literal arguments). */
    private static final Pattern STEP = Pattern.compile("\\.([A-Za-z]+)(\\((?:\\s*(?:'[^']*'|\"[^\"]*\"|-?[0-9]+)\\s*(?:,\\s*(?:'[^']*'|\"[^\"]*\"|-?[0-9]+)\\s*)*)?\\))?");

    private ExpressionPolicy() {
    }

    /** Errors for the filter, transform and file name of every route. */
    public static List<String> check(OmbProperties config) {
        List<String> errors = new ArrayList<>();
        for (int i = 0; i < config.routes().size(); i++) {
            BridgeRouteDefinition route = config.routes().get(i);
            String path = "omb.routes[" + i + "]";
            errors.addAll(check(path + ".filter", route.filter()));
            errors.addAll(check(path + ".transform", route.transform()));
            if (route.target() != null) {
                errors.addAll(check(path + ".target.file-name", route.target().fileName()));
            }
        }
        return errors;
    }

    /** Errors for one expression; empty if it only uses message data. */
    public static List<String> check(String path, String expression) {
        if (expression == null || expression.isEmpty()) {
            return List.of();
        }
        for (String token : tokens(expression)) {
            String inner = token.substring(token.indexOf('{') + 1, token.length() - 1).trim();
            if (!allowed(inner)) {
                return List.of(path + ": " + token + " is not allowed. Expressions can use only body,"
                        + " header.<name>, headers.<name>, date:, messageId, exchangeId, routeId, uuid,"
                        + " messageTimestamp and the string methods " + METHODS_TEXT + ".");
            }
        }
        return List.of();
    }

    /** Every ${...} and $simple{...}; a nested one makes the outer token refused as a whole. */
    private static List<String> tokens(String expression) {
        List<String> tokens = new ArrayList<>();
        int i = 0;
        while (i < expression.length()) {
            int start = next(expression, i);
            if (start < 0) {
                break;
            }
            int open = expression.indexOf('{', start);
            int depth = 0;
            int end = -1;
            for (int j = open; j < expression.length(); j++) {
                char c = expression.charAt(j);
                if (c == '{') {
                    depth++;
                } else if (c == '}' && --depth == 0) {
                    end = j;
                    break;
                }
            }
            if (end < 0) {
                // Unterminated: Camel refuses it when the route is built.
                tokens.add(expression.substring(start) + "}");
                break;
            }
            tokens.add(expression.substring(start, end + 1));
            i = end + 1;
        }
        return tokens;
    }

    private static int next(String expression, int from) {
        int plain = expression.indexOf("${", from);
        int simple = expression.indexOf("$simple{", from);
        if (plain < 0) {
            return simple;
        }
        return simple < 0 ? plain : Math.min(plain, simple);
    }

    private static boolean allowed(String inner) {
        if (inner.contains("{")) {
            return false;
        }
        if (PLAIN.contains(inner) || DATE.matcher(inner).matches()) {
            return true;
        }
        Matcher header = HEADER.matcher(inner);
        if (header.matches()) {
            return chain(header.group(3));
        }
        Matcher body = BODY.matcher(inner);
        return body.matches() && chain(body.group(1));
    }

    private static boolean chain(String rest) {
        Matcher step = STEP.matcher(rest);
        int at = 0;
        while (at < rest.length()) {
            if (!step.find(at) || step.start() != at || !METHOD_SET.contains(step.group(1))) {
                return false;
            }
            at = step.end();
        }
        return true;
    }
}
