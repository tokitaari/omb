package io.github.tokitaari.omb.build;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/** T-291: the release workflow builds, signs and publishes the archives of the installer. */
class InstallerReleaseTest {

    @Test
    void theArchivesHaveTheDigestOfThePushedImageAndAreSigned() throws IOException {
        String workflow = Files.readString(Path.of(".github/workflows/release.yml"));
        int push = workflow.indexOf("uses: docker/build-push-action@");
        int build = workflow.indexOf("dev/build-installer.py --digest \"$DIGEST\" --out dist --offline amd64 --offline arm64");
        int sign = workflow.indexOf("cosign sign-blob --yes --bundle \"$archive.sigstore.json\" \"$archive\"");
        int sums = workflow.indexOf("sha256sum -- * > SHA256SUMS");
        int release = workflow.indexOf("gh release create");

        // The digest exists only after the push. The checksums cover all files of the release.
        assertThat(push).isPositive();
        assertThat(build).isGreaterThan(push);
        assertThat(sign).isGreaterThan(build);
        assertThat(sums).isGreaterThan(sign);
        assertThat(release).isGreaterThan(sums);
        assertThat(workflow.substring(push, build)).contains("DIGEST: ${{ steps.image.outputs.digest }}");
    }

    @Test
    void thePostgresImageComesFromTheMirrorAndNotFromDockerHub() throws IOException {
        assertThat(Files.readString(Path.of("dev/build-installer.py")))
                .contains("default=\"mirror.gcr.io/library/postgres\"", "--require-hashes");
    }
}
