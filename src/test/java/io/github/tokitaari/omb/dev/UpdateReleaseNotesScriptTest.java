package io.github.tokitaari.omb.dev;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code dev/update-release-notes.sh} puts the current CHANGELOG.md section of a version on its
 * GitHub release page. It keeps the "### Installation" block that the release workflow added. The
 * tests put a fake {@code gh} first on the PATH. The fake gives the release bodies from files and
 * records each PATCH. See docs/testing/test-catalog.md (T-226).
 */
class UpdateReleaseNotesScriptTest {

    static final Path SCRIPT = Path.of("dev/update-release-notes.sh").toAbsolutePath();
    static final String INSTALLATION = """
            ### Installation
            - Image: `ghcr.io/tokitaari/omb:0.3.6` (linux/amd64, linux/arm64)
            - Jar: `java -jar omb-0.3.6.jar` (Java 21)""";

    @TempDir
    Path dir;

    // T-226 The page gets the current CHANGELOG section and keeps the Installation block
    @Test
    void thePageGetsTheCurrentSectionAndKeepsTheInstallationBlock() throws Exception {
        fakeGh(Map.of("0.3.6", "### Fixed\n- An old text.\n\n" + INSTALLATION));

        Result result = run("0.3.6");

        assertThat(result.code()).as(result.stderr()).isZero();
        assertThat(patched()).containsExactly("0.3.6");
        String body = Files.readString(dir.resolve("patch-0.3.6"));
        assertThat(body).isEqualTo(notes("0.3.6") + "\n\n" + INSTALLATION);
        assertThat(body).doesNotContain("An old text.");
        assertThat(result.stdout()).contains("0.3.6: updated");
    }

    // T-226 A page that already has the current text is not changed
    @Test
    void aPageWithTheCurrentTextIsNotChanged() throws Exception {
        fakeGh(Map.of("0.3.6", notes("0.3.6") + "\n\n" + INSTALLATION + "\n"));

        Result result = run("0.3.6");

        assertThat(result.code()).as(result.stderr()).isZero();
        assertThat(patched()).isEmpty();
        assertThat(result.stdout()).contains("0.3.6: no change");
    }

    // T-226 A dry run shows the change but changes no page
    @Test
    void aDryRunChangesNoPage() throws Exception {
        fakeGh(Map.of("0.3.6", "### Fixed\n- An old text.\n\n" + INSTALLATION));

        Result result = run("--dry-run", "0.3.6");

        assertThat(result.code()).as(result.stderr()).isZero();
        assertThat(patched()).isEmpty();
        assertThat(result.stdout()).contains("0.3.6: dry run", "-- An old text.");
    }

    // T-226 Without versions, the script updates each released version that has a page
    @Test
    void withoutVersionsEachReleasedVersionWithAPageIsUpdated() throws Exception {
        fakeGh(Map.of("0.3.6", "old\n\n" + INSTALLATION, "0.1.0", "old"));

        Result result = run();

        assertThat(result.code()).as(result.stderr()).isZero();
        assertThat(patched()).containsExactlyInAnyOrder("0.3.6", "0.1.0");
        assertThat(Files.readString(dir.resolve("patch-0.1.0"))).isEqualTo(notes("0.1.0"));
        assertThat(result.stdout()).contains("0.3.5: no release page");
    }

    // T-226 A version without a CHANGELOG section stops the script before any change
    @Test
    void aVersionWithoutChangelogSectionStopsTheScript() throws Exception {
        fakeGh(Map.of("0.3.6", "old"));

        Result result = run("0.3.6", "9.9.9");

        assertThat(result.code()).isOne();
        assertThat(patched()).isEmpty();
        assertThat(result.stderr()).contains("9.9.9");
    }

    // T-226 The workflow runs only by hand, can edit releases, and uses pinned actions
    @Test
    void theWorkflowRunsOnlyByHandAndCallsTheScript() throws Exception {
        String workflow = Files.readString(Path.of(".github/workflows/release-notes.yml"));

        assertThat(workflow).contains("workflow_dispatch:", "contents: write",
                "dev/update-release-notes.sh", "GH_TOKEN: ${{ github.token }}", "--dry-run");
        assertThat(workflow).doesNotContain("push:", "pull_request");
        assertThat(workflow.lines().filter(l -> l.contains("uses:")))
                .allMatch(l -> l.matches(".*@[0-9a-f]{40} # v.*"));
    }

    private String notes(String version) throws Exception {
        Process process = new ProcessBuilder("bash", "dev/release.sh", "notes", version).start();
        String out = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        return out.replaceAll("\\n+$", "");
    }

    /** A gh that serves "api repos/.../releases/tags/<v>" from files and records PATCH bodies. */
    private void fakeGh(Map<String, String> bodies) throws IOException {
        Path releases = Files.createDirectories(dir.resolve("releases"));
        for (Map.Entry<String, String> e : bodies.entrySet()) {
            Files.writeString(releases.resolve(e.getKey()), e.getValue());
        }
        Path bin = Files.createDirectories(dir.resolve("bin"));
        Path gh = bin.resolve("gh");
        Files.writeString(gh, """
                #!/usr/bin/env bash
                dir="%s"
                args="$*"
                case "$args" in
                  *"-X PATCH"*)
                    id="${args##*releases/}"; id="${id%%%% *}"
                    for a in "$@"; do case "$a" in body=*) printf '%%s' "${a#body=}" > "$dir/patch-$id";; esac; done
                    ;;
                  *releases/tags/*)
                    v="${args##*releases/tags/}"; v="${v%%%% *}"
                    [ -f "$dir/releases/$v" ] || { echo 'gh: Not Found (HTTP 404)' >&2; exit 1; }
                    case "$args" in
                      *".id"*) echo "$v" ;;
                      *) cat "$dir/releases/$v" ;;
                    esac
                    ;;
                  *) echo "unexpected: $args" >&2; exit 3 ;;
                esac
                """.formatted(dir));
        assertThat(gh.toFile().setExecutable(true)).isTrue();
    }

    private List<String> patched() throws IOException {
        List<String> ids = new ArrayList<>();
        try (var files = Files.list(dir)) {
            files.map(p -> p.getFileName().toString()).filter(n -> n.startsWith("patch-"))
                    .forEach(n -> ids.add(n.substring("patch-".length())));
        }
        return ids;
    }

    private Result run(String... args) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("bash", SCRIPT.toString()));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command);
        Map<String, String> env = builder.environment();
        env.put("PATH", dir.resolve("bin") + ":" + env.get("PATH"));
        env.put("GITHUB_REPOSITORY", "tokitaari/omb");
        builder.redirectError(dir.resolve("stderr").toFile());
        Process process = builder.start();
        String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(60, TimeUnit.SECONDS)).isTrue();
        return new Result(process.exitValue(), stdout, Files.readString(dir.resolve("stderr")));
    }

    record Result(int code, String stdout, String stderr) {
    }
}
