package io.github.tokitaari.omb.files;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Instant;

import io.github.tokitaari.omb.config.SftpConnection;
import io.github.tokitaari.omb.support.SftpServer;
import org.junit.jupiter.api.Test;

/**
 * Login, host key check and file access at a real OpenSSH server. See
 * docs/testing/test-catalog.md (T-391, T-392).
 */
class SftpFileShareIT {

    private static SftpConnection connection(String password, String key, String keyPassword, String hostKey) {
        return new SftpConnection(SftpServer.host(), SftpServer.port(), SftpServer.USER, password, key, keyPassword,
                hostKey);
    }

    /** T-391 */
    @Test
    void signsInWithAPasswordOrAKeyForEachTypeOfHostKey() {
        String rsaKey = SftpServer.privateKey("rsa").toString();
        String edKey = SftpServer.privateKey("ed25519").toString();
        for (String type : new String[] {"ed25519", "rsa"}) {
            String hostKey = SftpServer.hostKey(type);
            for (SftpConnection connection : new SftpConnection[] {
                    connection(SftpServer.PASSWORD, null, null, hostKey),
                    connection(null, rsaKey, null, hostKey),
                    connection(null, edKey, SftpServer.KEY_PASSWORD, hostKey)}) {
                try (SftpFileShare share = new SftpFileShare(connection)) {
                    assertThat(share.folderExists("")).isTrue();
                    assertThat(share.folderExists("not-there")).isFalse();
                }
            }
        }
        assertThatThrownBy(() -> new SftpFileShare(connection("wrong", null, null, SftpServer.hostKey("rsa"))))
                .hasMessageContaining("cannot connect to the SFTP server");
        assertThatThrownBy(() -> new SftpFileShare(connection(null, edKey, "wrong", SftpServer.hostKey("rsa"))))
                .hasMessageContaining("cannot connect to the SFTP server");
    }

    /** T-391 */
    @Test
    void refusesAServerWithAnotherHostKeyAndShowsItsFingerprint() {
        String other = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl";
        String fingerprint = SftpServer.run("ssh-keygen -lf /etc/ssh/ssh_host_ed25519_key.pub").split(" ")[1];
        assertThatThrownBy(() -> new SftpFileShare(connection(SftpServer.PASSWORD, null, null, other)))
                .hasMessageContaining(fingerprint)
                .hasMessageContaining("SHA256:+DiY3wvvV6TuJJhbpZisF/zLDA0zPMSvHdkr4UvCOqU");
    }

    /** T-392 */
    @Test
    void listsReadsAndDeletesFiles() {
        Instant time = Instant.parse("2026-05-04T03:02:01Z");
        SftpServer.write("share test/ä #1%", "a b.txt", "hello", time);
        SftpServer.write("share test/ä #1%/sub", "c.txt", "c", time);
        SftpServer.run("mkdir -p /home/omb/keep && touch /home/omb/keep/file && ln -s /home/omb/keep"
                + " '/home/omb/share test/link' && chown -R omb /home/omb/keep");
        try (SftpFileShare share = new SftpFileShare(
                connection(SftpServer.PASSWORD, null, null, SftpServer.hostKey("ed25519")))) {
            String folder = "share test/ä #1%";
            assertThat(share.list(folder)).containsExactlyInAnyOrder(
                    new FileShare.Entry("a b.txt", false, time, time, false),
                    share.list(folder).stream().filter(FileShare.Entry::folder).findFirst().orElseThrow());
            assertThat(new String(share.read(folder + "/a b.txt"))).isEqualTo("hello");
            assertThat(share.written(folder + "/a b.txt")).isEqualTo(time);
            assertThat(share.fileExists(folder)).isFalse();
            assertThat(share.list("share test")).filteredOn(FileShare.Entry::link).extracting(FileShare.Entry::name)
                    .containsExactly("link");
            share.delete(folder + "/a b.txt");
            assertThat(share.fileExists(folder + "/a b.txt")).isFalse();
            share.deleteFolder("share test");
            assertThat(share.folderExists("share test")).isFalse();
        }
        // The link is deleted, not the folder behind it.
        assertThat(SftpServer.files("keep")).containsExactly("file");
    }
}
