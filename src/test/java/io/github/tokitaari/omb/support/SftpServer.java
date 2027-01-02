package io.github.tokitaari.omb.support;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.testcontainers.containers.Container;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;

/** A real SFTP server (OpenSSH), started one time for each JVM. The user sees only the own home folder. */
public final class SftpServer {

    public static final String USER = "omb";
    public static final String PASSWORD = "omb-secret";
    public static final String KEY_PASSWORD = "key secret (1)";

    private static final String HOME = "/home/omb/";

    @SuppressWarnings("resource")
    public static final GenericContainer<?> CONTAINER = new GenericContainer<>(DockerImageName.parse(
            "atmoz/sftp:alpine"))
                    .withCommand(USER + ":" + PASSWORD + ":1001")
                    .withExposedPorts(22)
                    .waitingFor(Wait.forLogMessage(".*Server listening on.*", 1)
                            .withStartupTimeout(Duration.ofMinutes(1)));

    private static final Path KEYS;

    static {
        CONTAINER.start();
        // The home folder belongs to root in this image, because of chroot. Here, the user can create folders in it.
        // The tests sign in incorrectly on purpose, so the server must not block the client after that.
        run("mkdir -p /home/omb/.ssh && ssh-keygen -q -t ed25519 -N '" + KEY_PASSWORD + "' -f /tmp/ed25519"
                + " && ssh-keygen -q -t rsa -b 2048 -m PEM -N '' -f /tmp/rsa"
                + " && cat /tmp/ed25519.pub /tmp/rsa.pub > /home/omb/.ssh/authorized_keys"
                + " && chown -R omb /home/omb/.ssh && chmod 700 /home/omb/.ssh && chmod 600 /home/omb/.ssh/authorized_keys"
                + " && sed -i 's#^ChrootDirectory.*#ChrootDirectory none\\nPerSourcePenalties no#' /etc/ssh/sshd_config"
                + " && chown omb /home/omb && kill -HUP $(cat /var/run/sshd.pid /run/sshd.pid 2>/dev/null | head -1 || echo 1)");
        try {
            KEYS = Files.createTempDirectory("omb-sftp-keys");
            for (String name : List.of("ed25519", "rsa")) {
                CONTAINER.copyFileFromContainer("/tmp/" + name, KEYS.resolve(name).toString());
            }
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private SftpServer() {
    }

    public static String host() {
        return CONTAINER.getHost();
    }

    public static int port() {
        return CONTAINER.getMappedPort(22);
    }

    /** The public host key, type ed25519 or rsa. */
    public static String hostKey(String type) {
        return run("cut -d' ' -f1,2 /etc/ssh/ssh_host_" + type + "_key.pub").trim();
    }

    /** The private key file of the user: {@code ed25519} (with {@link #KEY_PASSWORD}) or {@code rsa} (no password). */
    public static Path privateKey(String type) {
        return KEYS.resolve(type);
    }

    /** Adds the connections {@code partner} (password) and {@code bykey} (key with a password). */
    public static void register(DynamicPropertyRegistry registry) {
        for (String name : List.of("partner", "bykey")) {
            registry.add("omb.sftp." + name + ".host", SftpServer::host);
            registry.add("omb.sftp." + name + ".port", SftpServer::port);
            registry.add("omb.sftp." + name + ".username", () -> USER);
        }
        registry.add("omb.sftp.partner.password", () -> PASSWORD);
        registry.add("omb.sftp.partner.host-key", () -> hostKey("ed25519"));
        registry.add("omb.sftp.bykey.private-key", () -> privateKey("ed25519").toString());
        registry.add("omb.sftp.bykey.private-key-password", () -> KEY_PASSWORD);
        registry.add("omb.sftp.bykey.host-key", () -> hostKey("rsa"));
    }

    /** Writes a file under a hidden name and then renames it. Creates the folder if necessary. */
    public static void write(String directory, String name, String content, Instant modified) {
        run("d=\"$1\"; mkdir -p \"$d\" && printf %s \"$3\" > \"$d/.upload\" && touch -d \"@$4\" \"$d/.upload\""
                + " && chown -R omb " + HOME + " && mv \"$d/.upload\" \"$d/$2\"",
                HOME + directory, name, content, String.valueOf(modified.getEpochSecond()));
    }

    /** The paths of all files below the directory, sorted. */
    public static List<String> files(String directory) {
        return run("cd \"$1\" 2>/dev/null && find . -type f | sed 's#^./##' | sort || true", HOME + directory)
                .lines().toList();
    }

    public static String read(String directory, String name) {
        return run("cat \"$1/$2\"", HOME + directory, name);
    }

    /** Ends the connections of all clients. The server stays in operation. */
    public static void endSessions() {
        run("pkill -u omb; true");
    }

    /** Runs a shell command in the container. */
    public static String run(String script, String... args) {
        String[] command = new String[args.length + 4];
        command[0] = "sh";
        command[1] = "-c";
        command[2] = script;
        command[3] = "sh";
        System.arraycopy(args, 0, command, 4, args.length);
        try {
            Container.ExecResult result = CONTAINER.execInContainer(command);
            if (result.getExitCode() != 0) {
                throw new IllegalStateException(script + " failed: " + result.getStdout() + result.getStderr());
            }
            return result.getStdout();
        } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
