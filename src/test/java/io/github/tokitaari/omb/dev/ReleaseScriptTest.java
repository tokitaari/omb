package io.github.tokitaari.omb.dev;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code dev/release.sh} keeps the versions of the jar, the Helm chart, the CHANGELOG and the git
 * tag equal. It tells the release workflow when to release. Each test makes a small project in a
 * temporary folder (pom.xml, Chart.yaml, CHANGELOG.md, git repository) and runs the script on it.
 * The last test runs it on this repository. See docs/testing/test-catalog.md (T-139 to T-142, T-187).
 */
class ReleaseScriptTest {

    static final Path SCRIPT = Path.of("dev/release.sh").toAbsolutePath();

    @TempDir
    Path dir;

    // T-139 A version that is not released yet passes the checks and is not released
    @Test
    void anUnreleasedNextVersionPassesTheChecksAndIsNotReleased() throws Exception {
        project("0.2.0", "0.2.0", "0.2.0", changelog("- Something new.", "0.1.0"));
        tag("0.1.0");

        assertThat(run("version")).isEqualTo(new Result(0, "0.2.0"));
        assertThat(run("check").code()).isZero();
        assertThat(run("pr-check").code()).isZero();
        assertThat(run("plan")).isEqualTo(new Result(0, "none"));
    }

    // T-140 Versions that do not fit together are refused with a message that names the file
    @Test
    void versionsThatDoNotFitTogetherAreRefused() throws Exception {
        project("0.2.0-SNAPSHOT", "0.2.0", "0.2.0", changelog("", "0.1.0"));
        assertThat(run("check")).satisfies(r -> {
            assertThat(r.code()).isOne();
            assertThat(r.output()).contains("pom.xml", "0.2.0-SNAPSHOT", "MAJOR.MINOR.PATCH");
        });

        project("0.2.0", "0.1.0", "0.2.0", changelog("", "0.1.0"));
        assertThat(run("check").output()).contains("Chart.yaml", "version 0.1.0", "0.2.0");

        project("0.2.0", "0.2.0", "0.1.0", changelog("", "0.1.0"));
        assertThat(run("check").output()).contains("Chart.yaml", "appVersion 0.1.0");

        // Skips a version: after 0.1.0, only 0.1.1, 0.2.0 or 1.0.0 can follow.
        project("0.3.0", "0.3.0", "0.3.0", changelog("", "0.1.0"));
        assertThat(run("check").output()).contains("0.3.0", "0.1.1, 0.2.0 or 1.0.0");

        // The CHANGELOG has a newer release than the pom.
        project("0.1.0", "0.1.0", "0.1.0", changelog("", "0.2.0", "0.1.0"));
        assertThat(run("check").output()).contains("CHANGELOG.md", "0.2.0", "newer");

        // Entries left under [Unreleased] although the version is cut.
        project("0.1.0", "0.1.0", "0.1.0", changelog("- Forgotten.", "0.1.0"));
        assertThat(run("check").output()).contains("[Unreleased]", "0.1.0");

        // A released version without its link at the end of the CHANGELOG.
        project("0.1.0", "0.1.0", "0.1.0", changelog("", "0.1.0").replace("[0.1.0]: ", "[0.0.9]: "));
        assertThat(run("check").output()).contains("link", "[0.1.0]:");

        // No [Unreleased] section at all.
        project("0.1.0", "0.1.0", "0.1.0", changelog("", "0.1.0").replace("## [Unreleased]\n", ""));
        assertThat(run("check").output()).contains("## [Unreleased]");

        // Every refusal also fails the pull request check.
        assertThat(run("pr-check").code()).isOne();
    }

    // T-187 The Ansible collection carries the same version, if the project has one
    @Test
    void theAnsibleCollectionCarriesTheSameVersion() throws Exception {
        project("0.2.0", "0.2.0", "0.2.0", changelog("- Something new.", "0.1.0"));
        tag("0.1.0");
        collection("0.2.0", "0.2.0");
        assertThat(run("check").code()).isZero();

        collection("0.1.0", "0.2.0");
        assertThat(run("check")).satisfies(r -> {
            assertThat(r.code()).isOne();
            assertThat(r.output()).contains("deploy/ansible/galaxy.yml", "version 0.1.0", "0.2.0");
        });

        collection("0.2.0", "0.1.0");
        assertThat(run("check").output()).contains("roles/omb_rhel/defaults/main.yml", "omb_version 0.1.0");

        // Every role of the collection is checked.
        collection("0.2.0", "0.2.0");
        Path second = dir.resolve("deploy/ansible/roles/omb_kubernetes/defaults/main.yml");
        Files.createDirectories(second.getParent());
        Files.writeString(second, "---\nomb_version: \"0.1.0\"\n");
        assertThat(run("check").output()).contains("roles/omb_kubernetes/defaults/main.yml", "omb_version 0.1.0");
        assertThat(run("pr-check").code()).isOne();
    }

    // T-141 A cut version is released one time; after that, pull requests must increase the version
    @Test
    void aCutVersionIsReleasedOnceAndThenTheVersionMustBeRaised() throws Exception {
        project("0.2.0", "0.2.0", "0.2.0", changelog("", "0.2.0", "0.1.0"));
        tag("0.1.0");

        assertThat(run("check").code()).isZero();
        assertThat(run("plan")).isEqualTo(new Result(0, "release"));
        assertThat(run("notes", "0.2.0")).isEqualTo(new Result(0, "### Added\n- Feature of 0.2.0."));
        assertThat(run("notes", "0.1.0")).isEqualTo(new Result(0, "### Added\n- Feature of 0.1.0."));
        assertThat(run("notes", "9.9.9")).satisfies(r -> {
            assertThat(r.code()).isOne();
            assertThat(r.output()).contains("9.9.9");
        });

        tag("0.2.0");
        assertThat(run("plan")).isEqualTo(new Result(0, "none"));
        assertThat(run("check").code()).isZero();
        assertThat(run("pr-check")).satisfies(r -> {
            assertThat(r.code()).isOne();
            assertThat(r.output()).contains("0.2.0 is already released", "pom.xml", "Chart.yaml");
        });
    }

    // T-142 This repository's versions fit together and the release notes are not empty
    @Test
    void thisRepositoryPassesTheChecks() throws Exception {
        Result version = run(Path.of("").toAbsolutePath(), "version");
        assertThat(version.output()).matches("\\d+\\.\\d+\\.\\d+");
        assertThat(run(Path.of("").toAbsolutePath(), "check")).isEqualTo(new Result(0, ""));
        String changelog = Files.readString(Path.of("CHANGELOG.md"));
        if (changelog.contains("## [" + version.output() + "] - ")) {
            assertThat(run(Path.of("").toAbsolutePath(), "notes", version.output()).output())
                    .contains("### ").doesNotContain("## [");
        }
    }

    record Result(int code, String output) {
    }

    private Result run(String... args) throws IOException, InterruptedException {
        return run(dir, args);
    }

    private static Result run(Path root, String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("bash", SCRIPT.toString(), "-C", root.toString()));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        return new Result(process.exitValue(), output.strip());
    }

    private void project(String pom, String chartVersion, String appVersion, String changelog) throws Exception {
        Files.writeString(dir.resolve("pom.xml"), """
                <?xml version="1.0" encoding="UTF-8"?>
                <project>
                  <parent>
                    <groupId>org.springframework.boot</groupId>
                    <artifactId>spring-boot-starter-parent</artifactId>
                    <version>4.2.0</version>
                  </parent>
                  <groupId>io.github.tokitaari</groupId>
                  <artifactId>omb</artifactId>
                  <version>%s</version>
                  <properties>
                    <camel.version>4.24.0</camel.version>
                  </properties>
                </project>
                """.formatted(pom));
        Path chart = dir.resolve("deploy/helm/omb/Chart.yaml");
        Files.createDirectories(chart.getParent());
        Files.writeString(chart, """
                apiVersion: v2
                name: omb
                type: application
                version: %s
                appVersion: "%s"
                """.formatted(chartVersion, appVersion));
        Files.writeString(dir.resolve("CHANGELOG.md"), changelog);
        if (!Files.exists(dir.resolve(".git"))) {
            git("init", "-q");
            git("-c", "user.name=t", "-c", "user.email=t@example.org", "commit", "-q", "--allow-empty", "-m", "start");
        }
    }

    private void collection(String galaxyVersion, String roleVersion) throws IOException {
        Path galaxy = dir.resolve("deploy/ansible/galaxy.yml");
        Path defaults = dir.resolve("deploy/ansible/roles/omb_rhel/defaults/main.yml");
        Files.createDirectories(defaults.getParent());
        Files.writeString(galaxy, "namespace: tokitaari\nname: omb\nversion: %s\n".formatted(galaxyVersion));
        Files.writeString(defaults, "---\nomb_image: ghcr.io/tokitaari/omb\nomb_version: \"%s\"\n".formatted(roleVersion));
    }

    private void tag(String version) throws Exception {
        git("tag", version);
    }

    private void git(String... args) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", dir.toString()));
        command.addAll(List.of(args));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        assertThat(process.waitFor()).isZero();
    }

    /** A CHANGELOG with the given [Unreleased] entries and released versions, newest first. */
    private static String changelog(String unreleased, String... released) {
        StringBuilder text = new StringBuilder("# Changelog\n\nIntro.\n\n## [Unreleased]\n");
        if (!unreleased.isEmpty()) {
            text.append("\n### Added\n").append(unreleased).append('\n');
        }
        for (String version : released) {
            text.append("\n## [").append(version).append("] - 2026-12-11\n\n### Added\n- Feature of ")
                    .append(version).append(".\n");
        }
        text.append('\n');
        if (released.length > 0) {
            text.append("[Unreleased]: https://github.com/tokitaari/omb/compare/").append(released[0])
                    .append("...HEAD\n");
        }
        for (int i = 0; i < released.length; i++) {
            text.append('[').append(released[i]).append("]: https://github.com/tokitaari/omb/");
            text.append(i + 1 < released.length
                    ? "compare/" + released[i + 1] + "..." + released[i]
                    : "releases/tag/" + released[i]);
            text.append('\n');
        }
        return text.toString();
    }
}
