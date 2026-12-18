package io.github.tokitaari.omb.dev;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code dev/publish-chart.sh} pushes the packaged chart and shows the reference that the release
 * workflow signs. Sometimes ghcr.io refuses to tag a manifest that it received a short time before
 * ("failed to perform "Tag" on destination: sha256:...: not found", release 0.3.1). Thus the script
 * tries the push again. The tests put a fake {@code helm} first on the PATH. The fake fails a given
 * number of times and counts its calls. See docs/testing/test-catalog.md (T-202).
 */
class PublishChartScriptTest {

    static final Path SCRIPT = Path.of("dev/publish-chart.sh").toAbsolutePath();
    static final String DIGEST = "sha256:f3ed7d28dd6f0c391031f4c439e11509f6afb68ec936f9fef7431dbfc7f719f3";
    static final String TAG_ERROR =
            "Error: failed to perform \"Tag\" on destination: sha256:c8c98b70: not found";

    @TempDir
    Path dir;

    // T-202 A push that fails at first is tried again and then prints the signed reference
    @Test
    void aPushThatFailsAtFirstIsTriedAgain() throws Exception {
        fakeHelm(2);

        Result result = run();

        assertThat(result.code()).isZero();
        assertThat(result.stdout()).isEqualTo("ghcr.io/tokitaari/charts/omb@" + DIGEST);
        assertThat(calls()).isEqualTo(3);
        assertThat(result.stderr()).contains(TAG_ERROR, "attempt 1 of 5", "attempt 2 of 5");
    }

    // T-202 A push that keeps failing gives up after the last attempt with helm's error
    @Test
    void aPushThatKeepsFailingGivesUp() throws Exception {
        fakeHelm(99);

        Result result = run();

        assertThat(result.code()).isOne();
        assertThat(result.stdout()).isEmpty();
        assertThat(calls()).isEqualTo(5);
        assertThat(result.stderr()).contains(TAG_ERROR, "ERROR: helm push failed 5 times");
    }

    // T-202 A push that works immediately runs helm one time
    @Test
    void aPushThatWorksAtOnceRunsHelmOnce() throws Exception {
        fakeHelm(0);

        Result result = run();

        assertThat(result.code()).isZero();
        assertThat(result.stdout()).isEqualTo("ghcr.io/tokitaari/charts/omb@" + DIGEST);
        assertThat(calls()).isEqualTo(1);
    }

    /** A helm that fails the first {@code failures} pushes like ghcr.io did, then succeeds. */
    private void fakeHelm(int failures) throws IOException {
        Path bin = Files.createDirectories(dir.resolve("bin"));
        Path helm = bin.resolve("helm");
        Files.writeString(helm, """
                #!/usr/bin/env bash
                count_file="%s"
                count=$(( $(cat "$count_file" 2>/dev/null || echo 0) + 1 ))
                echo "$count" > "$count_file"
                if [ "$count" -le %d ]; then
                  echo 'Pushed: ghcr.io/tokitaari/charts/omb:0.3.1' >&2
                  echo '%s' >&2
                  exit 1
                fi
                echo 'Pushed: ghcr.io/tokitaari/charts/omb:0.3.1'
                echo 'Digest: %s'
                """.formatted(dir.resolve("calls"), failures, TAG_ERROR, DIGEST));
        assertThat(helm.toFile().setExecutable(true)).isTrue();
    }

    private int calls() throws IOException {
        return Integer.parseInt(Files.readString(dir.resolve("calls")).strip());
    }

    private Result run() throws IOException, InterruptedException {
        ProcessBuilder builder = new ProcessBuilder(List.of("bash", SCRIPT.toString(),
                "dist/omb-0.3.1.tgz", "oci://ghcr.io/tokitaari/charts"));
        Map<String, String> env = builder.environment();
        env.put("PATH", dir.resolve("bin") + ":" + env.get("PATH"));
        env.put("OMB_PUSH_RETRY_DELAY", "0");
        builder.redirectError(dir.resolve("stderr").toFile());
        Process process = builder.start();
        String stdout = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
        return new Result(process.exitValue(), stdout.strip(), Files.readString(dir.resolve("stderr")));
    }

    record Result(int code, String stdout, String stderr) {
    }
}
