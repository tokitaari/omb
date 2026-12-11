package io.github.tokitaari.omb.dev;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The image runs on a Java runtime made with jlink that holds only the modules listed in
 * {@code ARG JAVA_MODULES} of the Dockerfile. This test runs jdeps on the packaged jar (it runs
 * after {@code mvn package}) and fails when a dependency needs a module that is not in the list,
 * so a new library cannot break the image at runtime unnoticed. See docs/testing/test-catalog.md
 * (T-176).
 */
class ImageJavaModulesIT {

    static final Path DOCKERFILE = Path.of("Dockerfile");

    // Loaded at runtime by name or as a service provider, so jdeps cannot see them.
    static final Set<String> RUNTIME_MODULES = Set.of(
            "jdk.charsets",        // IBM MQ code pages (EBCDIC) and other non-standard charsets
            "jdk.crypto.ec",       // elliptic-curve TLS (ECDHE, ECDSA certificates)
            "jdk.localedata",      // locale formats beyond English
            "jdk.naming.dns",      // DNS lookups through JNDI
            "jdk.security.auth",   // JAAS login modules (Kerberos)
            "jdk.security.jgss",   // Kerberos / SPNEGO
            "jdk.zipfs");          // zip file system provider

    @TempDir
    Path dir;

    // T-176 The jlink module list of the image covers every module the jar needs
    @Test
    void imageModulesCoverEveryModuleTheJarNeeds() throws Exception {
        Set<String> listed = listedModules();
        Set<String> needed = jdepsModules(unpack(packagedJar()));

        assertThat(needed).as("jdeps found modules of java.base, java.sql, ... in the jar").contains("java.base");
        assertThat(listed).as("modules missing from ARG JAVA_MODULES in the Dockerfile").containsAll(needed);
        assertThat(listed).as("modules loaded at runtime missing from ARG JAVA_MODULES").containsAll(RUNTIME_MODULES);
    }

    static Set<String> listedModules() throws IOException {
        Matcher m = Pattern.compile("(?m)^ARG JAVA_MODULES=(\\S+)$").matcher(Files.readString(DOCKERFILE));
        assertThat(m.find()).as("Dockerfile has ARG JAVA_MODULES=<comma-separated modules>").isTrue();
        return new TreeSet<>(Arrays.asList(m.group(1).split(",")));
    }

    static Path packagedJar() throws IOException {
        List<Path> jars = new ArrayList<>();
        try (DirectoryStream<Path> s = Files.newDirectoryStream(Path.of("target"), "omb-*.jar")) {
            s.forEach(jars::add);
        }
        jars.removeIf(p -> p.getFileName().toString().endsWith("-plain.jar"));
        assertThat(jars).as("exactly one packaged jar in target/").hasSize(1);
        return jars.get(0);
    }

    Path unpack(Path jar) throws IOException {
        Path root = dir.resolve("jar");
        try (ZipInputStream in = new ZipInputStream(Files.newInputStream(jar))) {
            for (ZipEntry e; (e = in.getNextEntry()) != null; ) {
                Path target = root.resolve(e.getName()).normalize();
                if (!target.startsWith(root)) {
                    continue;
                }
                if (e.isDirectory()) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
                }
            }
        }
        return root;
    }

    static Set<String> jdepsModules(Path root) throws Exception {
        Path jdeps = Path.of(System.getProperty("java.home"), "bin", "jdeps");
        assertThat(jdeps).as("jdeps of the JDK running the tests").exists();
        Process p = new ProcessBuilder(jdeps.toString(), "--ignore-missing-deps", "--print-module-deps",
                "--multi-release", "21", "--recursive",
                "--class-path", root.resolve("BOOT-INF/lib") + "/*", root.resolve("BOOT-INF/classes").toString())
                .redirectErrorStream(true).start();
        String out;
        try (InputStream in = p.getInputStream()) {
            out = new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
        }
        assertThat(p.waitFor(5, TimeUnit.MINUTES)).isTrue();
        assertThat(p.exitValue()).as(out).isZero();
        String last = out.lines().reduce((a, b) -> b).orElse("");
        return Arrays.stream(last.split(",")).map(String::trim).filter(s -> !s.isEmpty())
                .collect(Collectors.toCollection(TreeSet::new));
    }
}
