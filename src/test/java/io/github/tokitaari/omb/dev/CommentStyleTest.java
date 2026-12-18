package io.github.tokitaari.omb.dev;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/**
 * The comments in the code, the scripts and the configuration files follow Simplified Technical
 * English, as the guides do ({@link DocsStyleTest}). The main code has a Javadoc comment on each
 * type and on each public or protected method that does not override another method.
 * Constructors need no comment. See
 * docs/testing/test-catalog.md (T-227 to T-229).
 */
class CommentStyleTest {

    /** File types and the comment syntax that they use. */
    private static final Pattern HASH_FILES = Pattern.compile(".*(\\.sh|\\.py|\\.ya?ml|\\.ks|/Dockerfile[^/]*)$");
    private static final Pattern SLASH_FILES = Pattern.compile(".*\\.(java|js|css)$");
    private static final Pattern MARKUP_FILES = Pattern.compile(".*\\.html$");

    private static final Pattern BLOCK = Pattern.compile("(?s)/\\*(.*?)\\*/");
    private static final Pattern LINE = Pattern.compile("(?m)^[ \\t]*//(.*)$");
    private static final Pattern HASH = Pattern.compile("(?m)^[ \\t]*#(?![!#])(.*)$");
    private static final Pattern MARKUP = Pattern.compile("(?s)<!--(.*?)-->");
    private static final Pattern CODE = Pattern.compile("\\{@\\w+[^}]*}|`[^`\\n]+`");

    // T-227 No comment sentence has more than 25 words
    @Test
    void commentSentencesHaveAtMost25Words() throws IOException {
        List<String> tooLong = new ArrayList<>();
        for (Path file : files()) {
            for (String sentence : sentences(file)) {
                if (sentence.split("\\s+").length > DocsStyleTest.MAX_WORDS) {
                    tooLong.add(file + ": " + sentence);
                }
            }
        }
        assertThat(tooLong).isEmpty();
    }

    // T-228 Comments use only approved words
    @Test
    void commentsUseOnlyApprovedWords() throws IOException {
        List<String> found = new ArrayList<>();
        for (Path file : files()) {
            for (String sentence : sentences(file)) {
                Matcher word = DocsStyleTest.NOT_APPROVED.matcher(sentence);
                if (word.find()) {
                    found.add(file + " (" + word.group() + "): " + sentence);
                }
            }
        }
        assertThat(found).isEmpty();
    }

    // T-229 Each type and each public or protected method of the main code has a Javadoc comment
    @Test
    void mainCodeHasJavadocOnTypesAndOnPublicMethods() throws IOException {
        List<String> missing = new ArrayList<>();
        Pattern declaration = Pattern.compile(
                "(?m)^(?:public |protected |final |abstract |static |sealed |non-sealed )*"
                        + "(?:class|record|interface|enum|@interface) (\\w+)"
                        + "|^    (?:public|protected) (?!class|record|interface|enum)[^=;(]*?(\\w+)\\(");
        try (Stream<Path> walk = Files.walk(Path.of("src/main/java"))) {
            for (Path file : walk.filter(p -> p.toString().endsWith(".java")).sorted().toList()) {
                String text = Files.readString(file);
                Matcher m = declaration.matcher(text);
                while (m.find()) {
                    String before = text.substring(0, m.start()).stripTrailing();
                    String className = file.getFileName().toString().replace(".java", "");
                    if (before.endsWith("@Override") || className.equals(m.group(2))) {
                        continue;
                    }
                    before = before.replaceAll("(\\s*@\\w+(\\.\\w+)*(\\([^)]*\\))?)+$", "").stripTrailing();
                    if (!before.endsWith("*/")) {
                        missing.add(file + ": " + (m.group(1) != null ? m.group(1) : m.group(2) + "()"));
                    }
                }
            }
        }
        assertThat(missing).isEmpty();
    }

    // The sentence splitter of the comments finds long sentences and ignores code and directives
    @Test
    void theCommentReaderFindsTheProse() {
        String java = """
                /** Sends {@code a.b.c} to the target. */
                // counts the retries
                int x = 1;
                """;
        assertThat(commentText(Path.of("A.java"), java)).contains("Sends X to the target.", "counts the retries");
        String yaml = """
                #!/bin/sh
                # Starts the bridge with `java -jar omb.jar`.
                key: value # the key
                """;
        assertThat(commentText(Path.of("a.yml"), yaml)).contains("Starts the bridge with X.")
                .doesNotContain("/bin/sh", "the key");
    }

    static List<Path> files() throws IOException {
        List<Path> roots = List.of(Path.of("src"), Path.of("dev"), Path.of("e2e"), Path.of("deploy"),
                Path.of("config"), Path.of(".github"), Path.of("Dockerfile"), Path.of("docker-compose.yml"));
        List<Path> result = new ArrayList<>();
        for (Path root : roots) {
            if (!Files.exists(root)) {
                continue;
            }
            try (Stream<Path> walk = Files.walk(root)) {
                walk.filter(Files::isRegularFile)
                        .filter(p -> !p.toString().matches(".*/(target|node_modules|\\.git)/.*"))
                        .filter(p -> !p.toString().matches(".*/(certs|vendor)/.*|.*\\.min\\.(js|css)$"))
                        .filter(p -> {
                            String s = "/" + p;
                            return HASH_FILES.matcher(s).matches() || SLASH_FILES.matcher(s).matches()
                                    || MARKUP_FILES.matcher(s).matches();
                        })
                        .sorted().forEach(result::add);
            }
        }
        return result;
    }

    static List<String> sentences(Path file) throws IOException {
        return DocsStyleTest.sentencesOf(commentText(file, Files.readString(file)));
    }

    /** The comments of a file as Markdown paragraphs, with code spans replaced by X. */
    static String commentText(Path file, String text) {
        String name = "/" + file;
        List<String> blocks = new ArrayList<>();
        if (SLASH_FILES.matcher(name).matches()) {
            // String literals can contain comment marks, for example "/css/**".
            text = text.replaceAll("\"(?:\\\\.|[^\"\\\\\\n])*\"", "\"\"");
            Matcher block = BLOCK.matcher(text);
            while (block.find()) {
                blocks.add(block.group(1).replaceAll("(?m)^[ \\t]*\\*+ ?", "").replaceAll("^\\*", ""));
            }
            text = BLOCK.matcher(text).replaceAll("");
            blocks.add(joinLines(LINE.matcher(text)));
        } else if (MARKUP_FILES.matcher(name).matches()) {
            Matcher markup = MARKUP.matcher(text);
            while (markup.find()) {
                blocks.add(markup.group(1));
            }
        } else {
            blocks.add(joinLines(HASH.matcher(text)));
        }
        StringBuilder prose = new StringBuilder();
        for (String b : blocks) {
            String clean = CODE.matcher(b.replaceAll("(?s)<pre>.*?</pre>", "")).replaceAll("X")
                    .replaceAll("(?m)^\\s*@(param|return|throws)\\s+(\\w+\\s+)?", "\n\n")
                    .replaceAll("(?m)^\\s*@(see|since|deprecated)\\b.*$", "")
                    .replaceAll("</?\\w+[^>]*>", " ");
            prose.append(clean).append("\n\n");
        }
        return prose.toString();
    }

    /** Line comments that follow each other form one paragraph. Indented lines are code examples. */
    private static String joinLines(Matcher lines) {
        StringBuilder out = new StringBuilder();
        int lastEnd = -2;
        while (lines.find()) {
            // A line indented by two or more spaces after the comment mark is an example of code.
            if (lines.group(1).matches("^ {2,}\\S.*|^\\t.*")) {
                lastEnd = -2;
                continue;
            }
            boolean next = lastEnd >= 0 && lines.start() == lastEnd + 1;
            boolean listItem = lines.group(1).strip().matches("^([-*]|\\d+\\.)\\s.*");
            out.append(!next ? "\n\n" : listItem ? "\n" : " ").append(lines.group(1).strip());
            lastEnd = lines.end();
        }
        return out.toString();
    }
}
