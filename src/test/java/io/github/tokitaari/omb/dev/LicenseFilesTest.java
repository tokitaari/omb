package io.github.tokitaari.omb.dev;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;

/**
 * Open Message Bridge is licensed under the Apache License 2.0: the repository carries the license
 * text and a NOTICE file, and every distributed form (image, Ansible collection, Helm chart) says so.
 * See docs/testing/test-catalog.md (T-188).
 */
class LicenseFilesTest {

    // T-188 The project, its image, its Ansible collection and its Helm chart are Apache 2.0
    @Test
    void theProjectAndEveryDistributedFormAreApacheLicensed() throws IOException {
        String license = read("LICENSE");
        assertThat(license)
                .contains("Apache License", "Version 2.0, January 2004", "http://www.apache.org/licenses/",
                        "TERMS AND CONDITIONS FOR USE, REPRODUCTION, AND DISTRIBUTION",
                        "END OF TERMS AND CONDITIONS", "APPENDIX: How to apply the Apache License to your work.");
        assertThat(read("NOTICE")).contains("Open Message Bridge", "Copyright 2026");

        String dockerfile = read("Dockerfile");
        assertThat(dockerfile)
                .contains("LABEL org.opencontainers.image.licenses=\"Apache-2.0\"")
                .containsPattern("(?m)^COPY LICENSE NOTICE /licenses/$");
        // The build context lets only listed files through.
        assertThat(read(".dockerignore")).containsPattern("(?m)^!LICENSE$").containsPattern("(?m)^!NOTICE$");
        assertThat(read(".github/workflows/release.yml")).contains("org.opencontainers.image.licenses=Apache-2.0");

        assertThat(read("deploy/ansible/galaxy.yml")).containsPattern("(?m)^license:\\s*\\n\\s*- Apache-2.0$")
                .doesNotContain("license_file");
        // The collection is also distributed on its own (ansible-galaxy collection build), so it carries a copy.
        assertThat(read("deploy/ansible/LICENSE")).isEqualTo(license);
        assertThat(read("deploy/helm/omb/Chart.yaml")).contains("artifacthub.io/license: Apache-2.0");
        assertThat(read("pom.xml")).contains("<name>Apache-2.0</name>");
    }

    private static String read(String file) throws IOException {
        return Files.readString(Path.of(file));
    }
}
