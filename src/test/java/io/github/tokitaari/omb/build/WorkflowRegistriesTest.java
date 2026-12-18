package io.github.tokitaari.omb.build;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;

/**
 * The CI and release workflows pull no image from Docker Hub. The release of 0.2.1 failed one time,
 * because the connection of the runner to Docker Hub was reset during the pull of Trivy. Now Trivy
 * comes from ghcr.io with the same digest, and the workflows pull it with retries before it runs.
 * The Temurin build image comes from mirror.gcr.io with the digest that the Dockerfile pins.
 * See docs/testing/test-catalog.md (T-190).
 */
class WorkflowRegistriesTest {

    private static final List<String> WORKFLOWS = List.of(".github/workflows/ci.yml", ".github/workflows/release.yml");

    private static String read(String file) throws IOException {
        return Files.readString(Path.of(file));
    }

    @Test
    void trivyComesFromGhcrByDigestAndIsPulledWithRetriesBeforeItRuns() throws IOException {
        for (String file : WORKFLOWS) {
            String workflow = read(file);
            assertThat(workflow).as(file)
                    .containsPattern("(?m)^  TRIVY_IMAGE: ghcr\\.io/aquasecurity/trivy@sha256:[0-9a-f]{64}$")
                    .doesNotContain("aquasec/trivy");
            int pull = workflow.indexOf("name: Pull Trivy");
            assertThat(pull).as(file + ": a step pulls Trivy").isPositive();
            assertThat(workflow.indexOf("\"$TRIVY_IMAGE\"")).as(file + ": Trivy is pulled before it runs")
                    .isGreaterThan(pull);
            String step = workflow.substring(pull, workflow.indexOf("- name:", pull + 1));
            assertThat(step).as(file).contains("for attempt in 1 2 3 4 5", "docker pull \"$TRIVY_IMAGE\"", "sleep");
        }
    }

    @Test
    void theImageIsBuiltFromTheMirrorWithTheDigestOfTheDockerfile() throws IOException {
        Matcher jdk = Pattern.compile("(?m)^ARG JDK_IMAGE=(eclipse-temurin:\\S+@sha256:[0-9a-f]{64})$")
                .matcher(read("Dockerfile"));
        assertThat(jdk.find()).as("Dockerfile pins the Temurin image of Docker Hub by digest").isTrue();
        for (String file : WORKFLOWS) {
            String workflow = read(file);
            // The workflows take the digest from the Dockerfile, so a Dependabot update of the Dockerfile
            // is used as it is.
            assertThat(workflow).as(file)
                    .contains("echo \"JDK_IMAGE=mirror.gcr.io/library/$(sed -n 's/^ARG JDK_IMAGE=//p' Dockerfile)\""
                            + " >> \"$GITHUB_ENV\"");
            assertThat(workflow).as(file).containsPattern("docker build --build-arg JDK_IMAGE=\"\\$JDK_IMAGE\"")
                    .doesNotContainPattern("docker build -t");
        }
        assertThat(read(".github/workflows/release.yml"))
                .containsPattern("(?m)^          build-args: \\|\\n            JDK_IMAGE=\\$\\{\\{ env\\.JDK_IMAGE \\}\\}$");
    }
}
