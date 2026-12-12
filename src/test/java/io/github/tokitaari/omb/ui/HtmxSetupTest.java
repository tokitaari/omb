package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;

/**
 * The web UI works with htmx 4: the settings it needs are in the page, events have their htmx 4 names
 * and nothing relies on attribute inheritance, which htmx 4 does only for attributes marked
 * ":inherited". The behaviour of the pages is checked live (manual live checks of the htmx 4 migration).
 * See docs/testing/test-catalog.md (T-191).
 */
class HtmxSetupTest {

    private static final Path TEMPLATES = Path.of("src/main/resources/templates");

    private static String read(Path file) throws IOException {
        return Files.readString(file);
    }

    @Test
    void thePomUsesHtmx4() throws IOException {
        assertThat(read(Path.of("pom.xml"))).containsPattern("<htmx\\.version>4\\.\\d+\\.\\d+</htmx\\.version>");
    }

    @Test
    void thePageKeepsTheBehaviourOfHtmx2() throws IOException {
        String layout = read(TEMPLATES.resolve("layout.html"));
        Matcher meta = Pattern.compile("<meta name=\"htmx-config\" content='([^']*)'>").matcher(layout);
        assertThat(meta.find()).isTrue();
        assertThat(meta.group(1))
                // No style element: the Content Security Policy forbids inline styles.
                .contains("\"includeIndicatorCSS\":false")
                // Error responses (such as 401 after the session ended) are not swapped into the page.
                .contains("\"noSwap\":[204,304,\"4xx\",\"5xx\"]")
                // No time limit, as in htmx 2: a connection test may take longer than a minute.
                .contains("\"defaultTimeout\":0")
                // Names of htmx 2 that htmx 4 ignores.
                .doesNotContain("includeIndicatorStyles", "allowEval", "allowScriptTags");
        assertThat(layout).contains("@{/webjars/htmx.org/dist/htmx.min.js}");
    }

    @Test
    void eventsHaveTheirHtmx4Names() throws IOException {
        String js = read(Path.of("src/main/resources/static/js/omb.js"));
        assertThat(js).contains("'htmx:after:settle'").doesNotContain("htmx:afterSettle");
    }

    @Test
    void attributesThatChildrenUseAreMarkedInherited() throws IOException {
        List<Path> templates;
        try (Stream<Path> files = Files.list(TEMPLATES)) {
            templates = files.filter(f -> f.toString().endsWith(".html")).toList();
        }
        Pattern opening = Pattern.compile("<(form|div|section|fieldset|table|tbody|ul)\\b[^>]*>", Pattern.DOTALL);
        Pattern request = Pattern.compile("\\bhx-(get|post)\\b|hx-(get|post)=");
        for (Path template : templates) {
            String html = read(template);
            Matcher tag = opening.matcher(html);
            while (tag.find()) {
                String element = tag.group();
                boolean requestsItself = request.matcher(element).find();
                // A container without a request of its own sets hx-target or hx-swap only for its children.
                if (!requestsItself) {
                    assertThat(element).as(template + ": " + element)
                            .doesNotContainPattern("\\bhx-(target|swap|trigger|confirm|include)=");
                }
            }
        }
        String config = read(TEMPLATES.resolve("config.html"));
        assertThat(config).contains("hx-target:inherited=\"#workspace\"", "hx-swap:inherited=\"outerHTML\"");
    }

    @Test
    void plainButtonsStillSendTheirNameAndValue() throws IOException {
        // htmx 2 sent the name and value of the clicked button; htmx 4 does so only for submit buttons.
        // The Edit and Remove buttons (type="button", name="id" or name="name") stay plain buttons, so
        // that Enter in a field does not trigger the first of them; omb.js adds their value.
        Pattern button = Pattern.compile("<button\\b[^>]*>", Pattern.DOTALL);
        int named = 0;
        try (Stream<Path> files = Files.list(TEMPLATES)) {
            for (Path template : files.filter(f -> f.toString().endsWith(".html")).toList()) {
                Matcher tag = button.matcher(read(template));
                while (tag.find()) {
                    String element = tag.group();
                    if (element.contains("hx-post") && element.contains(" name=")) {
                        assertThat(element).as(template + ": " + element).contains("type=\"button\"");
                        named++;
                    }
                }
            }
        }
        assertThat(named).isEqualTo(8);
        assertThat(read(Path.of("src/main/resources/static/js/omb.js")))
                .contains("addEventListener('htmx:config:request'", "button.matches('button[type=button][name]')",
                        "e.detail.ctx.request.body.set(button.name, button.value)");
    }
}
