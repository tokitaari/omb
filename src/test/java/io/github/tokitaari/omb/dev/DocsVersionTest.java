package io.github.tokitaari.omb.dev;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/** T-298: the commands in the installation guides have the version of {@code pom.xml}. */
class DocsVersionTest {

    private static final Pattern VERSION_IN_COMMAND = Pattern.compile(
            "(?:deploy/ansible,|omb:|omb-installer-|--version |OMB_VERSION=|omb_version: \"|cd omb-installer-)"
                    + "(\\d+\\.\\d+\\.\\d+)");

    @Test
    void theGuidesInstallTheCurrentVersion() throws IOException {
        Matcher pom = Pattern.compile("<artifactId>omb</artifactId>\\s*<version>([^<]+)</version>")
                .matcher(Files.readString(Path.of("pom.xml")));
        assertThat(pom.find()).isTrue();
        List<String> found = new ArrayList<>();
        for (String guide : List.of("docs/installation-guide.md", "deploy/ansible/README.md")) {
            Matcher version = VERSION_IN_COMMAND.matcher(Files.readString(Path.of(guide)));
            while (version.find()) {
                found.add(version.group(1));
            }
        }

        assertThat(found).hasSizeGreaterThan(8).containsOnly(pom.group(1));
    }
}
