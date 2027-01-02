package io.github.tokitaari.omb.dev;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/**
 * The guides are written in Simplified Technical English (ASD-STE100) and their links work.
 * The checks look only at prose: fenced code blocks, table rows, headings and inline code are
 * not checked for style. See docs/testing/test-catalog.md (T-223 to T-225 and T-419).
 */
class DocsStyleTest {

    /** Guides and other documents that must follow STE. */
    static final List<Path> STE_GUIDES = List.of(
            Path.of("README.md"),
            Path.of("docs/start-dev.md"),
            Path.of("docs/installation-guide.md"),
            Path.of("docs/administration-guide.md"),
            Path.of("docs/configuration-reference.md"),
            Path.of("docs/releasing.md"),
            Path.of("docs/adr/0001-technology-stack.md"),
            Path.of("docs/adr/0002-duplicate-detection-and-mq-format.md"),
            Path.of("docs/testing/rhel-vm.md"),
            Path.of("docs/testing/load-test.md"),
            Path.of("docs/testing/network-fault-test.md"),
            Path.of("docs/testing/testlab.md"),
            Path.of("docs/testing/testlab-vmware.md"),
            Path.of("docs/testing/test-catalog.md"),
            Path.of("deploy/ansible/README.md"),
            Path.of("deploy/ansible/CHANGELOG.md"),
            Path.of("CHANGELOG.md"));

    /** STE: a descriptive sentence has 25 words or fewer (a procedure sentence 20 or fewer). */
    static final int MAX_WORDS = 25;

    /** Words that are not approved STE words, or that STE replaces with a simpler word. */
    static final Pattern NOT_APPROVED = Pattern.compile(
            "(?i)(?<![\\w.-])(e\\.g\\.|i\\.e\\.|etc\\.|once|would|should|could|may|might|just|simply|"
                    + "please|via|utilize|in order to)(?![\\w-])");

    private static final Pattern FENCE = Pattern.compile("(?s)```.*?```");
    private static final Pattern COMMENT = Pattern.compile("(?s)<!--.*?-->");
    private static final Pattern CODE_SPAN = Pattern.compile("`[^`\\n]+`");
    private static final Pattern LINK = Pattern.compile("\\[([^\\]]*)\\]\\(([^)\\s]+)\\)");
    private static final Pattern PICTURE = Pattern.compile("!\\[([^\\]]*)\\]\\(\\s*([^)\\s]+)[^)]*\\)");
    private static final Pattern REFERENCE_PICTURE = Pattern.compile("!\\[[^\\]]*\\]\\[[^\\]]*\\]");
    private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s+(.*)$");

    @Test
    void relativeLinksAndAnchorsInAllDocumentsResolve() throws IOException {
        List<String> broken = new ArrayList<>();
        for (Path doc : allMarkdownFiles()) {
            String text = COMMENT.matcher(FENCE.matcher(Files.readString(doc)).replaceAll("")).replaceAll("");
            Matcher link = LINK.matcher(CODE_SPAN.matcher(text).replaceAll(""));
            while (link.find()) {
                String href = link.group(2);
                if (href.matches("^(https?|mailto):.*")) {
                    continue;
                }
                int hash = href.indexOf('#');
                String file = hash < 0 ? href : href.substring(0, hash);
                String anchor = hash < 0 ? null : href.substring(hash + 1);
                Path target = file.isEmpty() ? doc : doc.resolveSibling(file).normalize();
                if (!Files.exists(target)) {
                    broken.add(doc + ": " + href + " (no file " + target + ")");
                } else if (anchor != null && target.toString().endsWith(".md")
                        && !anchors(target).contains(anchor)) {
                    broken.add(doc + ": " + href + " (no heading #" + anchor + " in " + target + ")");
                }
            }
        }

        assertThat(broken).isEmpty();
    }

    @Test
    void eachPictureIsInADocumentAndHasAnAlternativeText() throws IOException {
        List<String> problems = new ArrayList<>();
        Set<Path> shown = new HashSet<>();
        for (Path doc : allMarkdownFiles()) {
            problems.addAll(pictureProblems(doc, Files.readString(doc), shown));
        }
        try (Stream<Path> pictures = Files.list(Path.of("docs/images"))) {
            pictures.filter(p -> !shown.contains(p)).sorted()
                    .forEach(p -> problems.add(p + " is in no document"));
        }

        assertThat(shown).isNotEmpty();
        assertThat(problems).isEmpty();
    }

    @Test
    void thePictureCheckFindsEachFormWithoutAlternativeText() {
        // Guards the check above, as for the sentence splitter.
        Set<Path> shown = new HashSet<>();

        List<String> problems = pictureProblems(Path.of("docs/a.md"), String.join("\n",
                "![](images/a.png)", "![ ](images/b.png )", "![](images/c.png \"A title\")",
                "![Good](images/d.png )", "![Good][overview]", "`![](images/code.png)`"), shown);

        assertThat(problems).containsExactly(
                "docs/a.md: images/a.png has no alternative text",
                "docs/a.md: images/b.png has no alternative text",
                "docs/a.md: images/c.png has no alternative text",
                "docs/a.md: ![Good][overview] must be a picture with its path in the same line");
        assertThat(shown).extracting(Path::toString).containsExactlyInAnyOrder(
                "docs/images/a.png", "docs/images/b.png", "docs/images/c.png", "docs/images/d.png");
    }

    /** Adds the pictures of a document to {@code shown} and returns the problems of these pictures. */
    private static List<String> pictureProblems(Path doc, String markdown, Set<Path> shown) {
        List<String> problems = new ArrayList<>();
        String text = CODE_SPAN.matcher(COMMENT.matcher(FENCE.matcher(markdown).replaceAll("")).replaceAll(""))
                .replaceAll("");
        Matcher picture = PICTURE.matcher(text);
        while (picture.find()) {
            shown.add(doc.resolveSibling(picture.group(2)).normalize());
            if (picture.group(1).isBlank()) {
                problems.add(doc + ": " + picture.group(2) + " has no alternative text");
            }
        }
        // The guides use only inline pictures. The checks here and in T-223 do not read references.
        Matcher reference = REFERENCE_PICTURE.matcher(text);
        while (reference.find()) {
            problems.add(doc + ": " + reference.group() + " must be a picture with its path in the same line");
        }
        return problems;
    }

    @Test
    void sentencesInTheGuidesHaveAtMost25Words() throws IOException {
        List<String> tooLong = new ArrayList<>();
        for (Path guide : STE_GUIDES) {
            for (String sentence : sentences(guide)) {
                int words = sentence.split("\\s+").length;
                if (words > MAX_WORDS) {
                    tooLong.add(guide + " (" + words + " words): " + sentence);
                }
            }
        }

        assertThat(tooLong).isEmpty();
    }

    @Test
    void theGuidesUseOnlyApprovedWords() throws IOException {
        List<String> found = new ArrayList<>();
        for (Path guide : STE_GUIDES) {
            for (String sentence : sentences(guide)) {
                Matcher word = NOT_APPROVED.matcher(sentence);
                while (word.find()) {
                    found.add(guide + ": \"" + word.group(1) + "\" in: " + sentence);
                }
            }
        }

        assertThat(found).isEmpty();
    }

    @Test
    void theSentenceSplitterFindsLongSentencesAndIgnoresCode() {
        // Guards the checks above: a check that finds nothing in a bad text proves nothing.
        String text = String.join("\n",
                "# A heading with many many many many many many many many many many many many many many words",
                "",
                "One short sentence. "
                        + "This sentence has far too many words because it goes on and on and on and on and on and on and on without a stop.",
                "",
                "```sh",
                "echo this code line would be long but it is code and so it is not checked by the test",
                "```",
                "",
                "| a table row with e.g. a word | that is not checked |",
                "",
                "- A list item with `a very long code span that counts as one word` only.",
                "",
                "[0.3.8]: https://github.com/tokitaari/omb/compare/0.3.7...0.3.8",
                "[0.3.7]: https://github.com/tokitaari/omb/compare/0.3.6...0.3.7");

        List<String> sentences = sentencesOf(text);

        assertThat(sentences).containsExactly(
                "One short sentence.",
                "This sentence has far too many words because it goes on and on and on and on and on and on and on without a stop.",
                "- A list item with X only.");
        assertThat(sentences.get(1).split("\\s+")).hasSizeGreaterThan(MAX_WORDS);
        assertThat(NOT_APPROVED.matcher("Use it, e.g. for tests.").find()).isTrue();
        assertThat(NOT_APPROVED.matcher("Send it once.").find()).isTrue();
        assertThat(NOT_APPROVED.matcher("The value maybe-not and the key may-retry.").find()).isFalse();
    }

    static List<String> sentences(Path doc) throws IOException {
        return sentencesOf(Files.readString(doc));
    }

    private static final Pattern LINK_DEFINITION = Pattern.compile("^\\[[^\\]]+\\]:\\s+\\S+$");

    static List<String> sentencesOf(String markdown) {
        String text = COMMENT.matcher(FENCE.matcher(markdown).replaceAll("")).replaceAll("");
        text = CODE_SPAN.matcher(text).replaceAll("X");
        text = LINK.matcher(text).replaceAll("$1");
        // Join the lines of a paragraph or list item; a blank line, a list item, a table row or a
        // heading starts a new block.
        List<String> blocks = new ArrayList<>();
        StringBuilder block = new StringBuilder();
        for (String line : text.split("\n", -1)) {
            String trimmed = line.trim();
            boolean starts = trimmed.isEmpty() || trimmed.startsWith("|") || HEADING.matcher(trimmed).matches()
                    || LINK_DEFINITION.matcher(trimmed).matches() || trimmed.matches("^([-*+]|\\d+\\.)\\s.*");
            if (starts && block.length() > 0) {
                blocks.add(block.toString());
                block.setLength(0);
            }
            // Link reference definitions (such as the version links at the end of the CHANGELOG) are not text.
            if (trimmed.isEmpty() || trimmed.startsWith("|") || HEADING.matcher(trimmed).matches()
                    || LINK_DEFINITION.matcher(trimmed).matches()) {
                continue;
            }
            block.append(block.length() > 0 ? " " : "").append(trimmed);
        }
        if (block.length() > 0) {
            blocks.add(block.toString());
        }
        List<String> sentences = new ArrayList<>();
        for (String b : blocks) {
            for (String s : b.split("(?<=[.!?])\\s+(?=[A-Z0-9\"*_(X-])")) {
                if (!s.isBlank()) {
                    sentences.add(s.trim());
                }
            }
        }
        return sentences;
    }

    /** GitHub heading anchors: lower case, punctuation removed, spaces become dashes. */
    static Set<String> anchors(Path doc) throws IOException {
        Set<String> anchors = new HashSet<>();
        Map<String, Integer> seen = new HashMap<>();
        for (String line : FENCE.matcher(Files.readString(doc)).replaceAll("").split("\n")) {
            Matcher heading = HEADING.matcher(line.trim());
            if (heading.matches()) {
                String slug = heading.group(1).toLowerCase(Locale.ROOT)
                        .replaceAll("[^\\p{L}\\p{N}_ -]", "").replace(' ', '-');
                int n = seen.merge(slug, 1, Integer::sum) - 1;
                anchors.add(n == 0 ? slug : slug + "-" + n);
            }
        }
        return anchors;
    }

    private static List<Path> allMarkdownFiles() throws IOException {
        try (Stream<Path> files = Files.walk(Path.of("."))) {
            return files.filter(p -> p.toString().endsWith(".md"))
                    .filter(p -> !p.toString().matches(".*/(target|node_modules|\\.git)/.*"))
                    .map(p -> Path.of(".").relativize(p).normalize())
                    .toList();
        }
    }
}
