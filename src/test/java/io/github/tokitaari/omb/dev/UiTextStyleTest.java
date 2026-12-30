package io.github.tokitaari.omb.dev;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/**
 * The texts that users and operators read follow Simplified Technical English, as the guides do
 * ({@link DocsStyleTest}). The test examines the visible texts of the web UI and the notes of the
 * Helm chart. It also examines the messages in the main code: errors, log messages and metric
 * descriptions. See
 * docs/testing/test-catalog.md (T-230 to T-232).
 */
class UiTextStyleTest {

    private static final Path TEMPLATES = Path.of("src/main/resources/templates");
    private static final Path MAIN_CODE = Path.of("src/main/java");
    private static final Path HELM_NOTES = Path.of("deploy/helm/omb/templates/NOTES.txt");

    private static final Pattern HIDDEN = Pattern.compile(
            "(?s)<!--.*?-->|<script\\b[^>]*>.*?</script>|<style\\b[^>]*>.*?</style>");
    private static final Pattern TEXT_ATTRIBUTE = Pattern.compile(
            "\\s(?:title|placeholder|aria-label|alt|hx-confirm|data-confirm)=\"([^\"]+)\"");
    private static final Pattern THYMELEAF_ATTRIBUTE = Pattern.compile("\\sth:[\\w-]+=\"([^\"]*)\"");
    private static final Pattern QUOTED = Pattern.compile("'((?:[^'\\\\]|\\\\.)*)'");
    private static final Pattern INLINE_EXPRESSION = Pattern.compile("\\[\\[.*?]]|\\[\\(.*?\\)]|\\$\\{[^}]*}");
    private static final Pattern BLOCK_TAG = Pattern.compile(
            "(?i)</?(p|div|li|ul|ol|td|th|tr|table|thead|tbody|h[1-6]|label|button|option|select|br|hr"
                    + "|section|legend|summary|details|dt|dd|dl|form|fieldset|header|footer|nav|main|input"
                    + "|textarea|pre|article|aside|figure|figcaption)\\b[^>]*>");
    private static final Pattern ANY_TAG = Pattern.compile("(?s)<[^>]*>");
    private static final Pattern STRING = Pattern.compile("\"((?:\\\\.|[^\"\\\\\\n])*)\"");
    private static final Pattern CODE_OR_COMMENT = Pattern.compile(
            "(?s)\"(?:\\\\.|[^\"\\\\\\n])*\"|'(?:\\\\.|[^'\\\\])'|//[^\\n]*|/\\*.*?\\*/");
    private static final Pattern JOIN = Pattern.compile("\\s*\\+\\s*");
    private static final Pattern JOIN_EXPRESSION = Pattern.compile("\\s*\\+\\s*[\\w.]+(\\([^\"()]*\\))*\\s*\\+\\s*");
    private static final Pattern SQL = Pattern.compile("(?i)^\\s*(select|insert|update|delete|create|alter|drop|with|left join)\\b.*");
    private static final Pattern WORD = Pattern.compile("[A-Za-z][a-z'-]*[,.:;]?");

    // T-230 Visible texts of the web UI
    @Test
    void webUiTextsAreInSimplifiedTechnicalEnglish() throws IOException {
        List<String> problems = new ArrayList<>();
        try (Stream<Path> paths = Files.list(TEMPLATES)) {
            for (Path template : paths.filter(p -> p.toString().endsWith(".html")).sorted().toList()) {
                problems.addAll(problems(template, templateTexts(Files.readString(template))));
            }
        }
        assertThat(problems).isEmpty();
    }

    // T-231 Messages in the main code
    @Test
    void messagesInTheMainCodeAreInSimplifiedTechnicalEnglish() throws IOException {
        List<String> problems = new ArrayList<>();
        try (Stream<Path> paths = Files.walk(MAIN_CODE)) {
            for (Path source : paths.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                problems.addAll(problems(source, messages(Files.readString(source))));
            }
        }
        assertThat(problems).isEmpty();
    }

    // T-232 Notes of the Helm chart
    @Test
    void helmNotesAreInSimplifiedTechnicalEnglish() throws IOException {
        String notes = Files.readString(HELM_NOTES).replaceAll("\\{\\{.*?}}", "X");
        assertThat(problems(HELM_NOTES, List.of(notes))).isEmpty();
    }

    @Test
    void theReadersFindTheTexts() {
        List<String> template = templateTexts("""
                <p>First sentence. Second <code th:text="${x}">x</code> sentence.</p>
                <button title="Stop the route" th:text="${on} ? 'Start it now' : 'Stop'">Go</button>
                <!-- hidden text -->
                """);
        assertThat(String.join(" | ", template))
                .contains("First sentence. Second x sentence.", "Stop the route", "Start it now")
                .doesNotContain("hidden");
        List<String> code = messages("""
                throw new IllegalStateException("route '" + id + "' could not start: "
                        + reason);
                String sql = "SELECT id FROM table WHERE a = 1 AND b = 2";
                // a comment with "three more words"
                LOG.warn("name the audience (for example api://omb) of the tokens");
                """);
        assertThat(code).containsExactly("route 'X' could not start: ",
                "name the audience (for example api://omb) of the tokens");
    }

    private static List<String> problems(Path file, List<String> texts) {
        List<String> problems = new ArrayList<>();
        for (String text : texts) {
            for (String sentence : DocsStyleTest.sentencesOf(text)) {
                if (sentence.split("\\s+").length > DocsStyleTest.MAX_WORDS) {
                    problems.add(file + " (too long): " + sentence);
                }
                Matcher word = DocsStyleTest.NOT_APPROVED.matcher(sentence);
                if (word.find()) {
                    problems.add(file + " (" + word.group() + "): " + sentence);
                }
            }
        }
        return problems;
    }

    /** The visible text blocks of a template and its texts in attributes. */
    static List<String> templateTexts(String html) {
        String text = HIDDEN.matcher(html).replaceAll(" ");
        List<String> texts = new ArrayList<>();
        Matcher attribute = TEXT_ATTRIBUTE.matcher(text);
        while (attribute.find()) {
            texts.add(attribute.group(1));
        }
        Matcher thymeleaf = THYMELEAF_ATTRIBUTE.matcher(text);
        while (thymeleaf.find()) {
            Matcher quoted = QUOTED.matcher(thymeleaf.group(1));
            while (quoted.find()) {
                if (quoted.group(1).trim().split("\\s+").length >= 3) {
                    texts.add(quoted.group(1));
                }
            }
        }
        text = TEXT_ATTRIBUTE.matcher(text).replaceAll(" ");
        text = THYMELEAF_ATTRIBUTE.matcher(text).replaceAll(" ");
        text = INLINE_EXPRESSION.matcher(text).replaceAll("X");
        text = BLOCK_TAG.matcher(text).replaceAll("\n\n");
        text = ANY_TAG.matcher(text).replaceAll("");
        for (String block : text.split("\\n\\s*\\n")) {
            String joined = String.join(" ", block.trim().split("\\s+"));
            if (!joined.isBlank()) {
                texts.add(joined);
            }
        }
        return texts;
    }

    /**
     * The string literals of the code that hold prose. Literals joined with "+" are one text; a
     * short expression between them becomes X. SQL and literals with fewer than 3 words are left out.
     */
    static List<String> messages(String java) {
        // Remove comments, but not a "//" or "/*" inside a string.
        String code = CODE_OR_COMMENT.matcher(java).replaceAll(m -> m.group().startsWith("\"")
                ? Matcher.quoteReplacement(m.group()) : " ");
        List<MatchResult> strings = STRING.matcher(code).results().toList();
        List<String> messages = new ArrayList<>();
        for (int i = 0; i < strings.size(); i++) {
            StringBuilder message = new StringBuilder(strings.get(i).group(1));
            while (i + 1 < strings.size()) {
                String gap = code.substring(strings.get(i).end(), strings.get(i + 1).start());
                if (JOIN.matcher(gap).matches()) {
                    message.append(strings.get(i + 1).group(1));
                } else if (JOIN_EXPRESSION.matcher(gap).matches()) {
                    message.append('X').append(strings.get(i + 1).group(1));
                } else {
                    break;
                }
                i++;
            }
            String text = message.toString().replaceAll("\\{}|%[sd]|\\\\n|\\\\\"", " X ");
            long words = Stream.of(text.trim().split("\\s+")).filter(w -> WORD.matcher(w).matches()).count();
            if (words >= 3 && !SQL.matcher(text).matches()) {
                messages.add(message.toString());
            }
        }
        return messages;
    }
}
