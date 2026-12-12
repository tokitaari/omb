package io.github.tokitaari.omb.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.WebApplicationType;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

/**
 * A configuration file named in spring.config.location or spring.config.additional-location must be a
 * file. When "docker run -v" mounts a host file that does not exist, Docker creates an empty folder in
 * its place, and Spring Boot skips a folder without an error: the bridge then started without its
 * users and nobody could log in. Now the start stops with a message that names the folder.
 * See docs/testing/test-catalog.md (T-189).
 */
class ConfigLocationCheckTest {

    @TempDir
    Path dir;

    private static StandardEnvironment environment(String name, String value) {
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test", Map.of(name, value)));
        return environment;
    }

    private static void check(StandardEnvironment environment) {
        new ConfigLocationCheck().postProcessEnvironment(environment, new SpringApplication());
    }

    @Test
    void aFolderInPlaceOfAFileStopsTheStart() throws IOException {
        Path folder = Files.createDirectory(dir.resolve("dev-local.yml"));
        assertThatThrownBy(() -> check(environment("spring.config.additional-location", "file:" + folder)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining(folder.toString())
                .hasMessageContaining("is a folder, not a file")
                .hasMessageContaining("docker run -v");
    }

    @Test
    void theDockerEnvironmentVariableIsCheckedToo() throws IOException {
        Path folder = Files.createDirectory(dir.resolve("dev-local.yml"));
        StandardEnvironment environment = new StandardEnvironment();
        environment.getPropertySources().addFirst(new SystemEnvironmentPropertySource(
                StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME,
                Map.of("SPRING_CONFIG_ADDITIONALLOCATION", "file:" + dir.resolve("other.yml") + ",file:" + folder)));
        Files.writeString(dir.resolve("other.yml"), "omb: {}\n");
        assertThatThrownBy(() -> check(environment)).hasMessageContaining(folder.toString());
    }

    @Test
    void springConfigLocationAndPlainPathsAreChecked() throws IOException {
        Path folder = Files.createDirectory(dir.resolve("application.yml"));
        assertThatThrownBy(() -> check(environment("spring.config.location", folder.toString())))
                .hasMessageContaining(folder.toString());
    }

    @Test
    void filesFoldersEndingInASlashOptionalAndClasspathLocationsPass() throws IOException {
        Path file = Files.writeString(dir.resolve("routes.yml"), "omb: {}\n");
        Path folder = Files.createDirectory(dir.resolve("conf.d"));
        Path optionalFolder = Files.createDirectory(dir.resolve("maybe.yml"));
        String locations = "file:" + file + ", file:" + folder + "/;optional:file:" + optionalFolder
                + ",classpath:/extra.yml";
        assertThatCode(() -> check(environment("spring.config.additional-location", locations)))
                .doesNotThrowAnyException();
        assertThatCode(() -> check(new StandardEnvironment())).doesNotThrowAnyException();
    }

    @Test
    void theCheckIsRegisteredAndRunsOnARealStart() throws IOException {
        assertThat(Collections.list(getClass().getClassLoader().getResources("META-INF/spring.factories")))
                .anySatisfy(url -> assertThat(new String(url.openStream().readAllBytes())).contains(
                        EnvironmentPostProcessor.class.getName() + "=\\\n" + ConfigLocationCheck.class.getName()));

        Path folder = Files.createDirectory(dir.resolve("dev-local.yml"));
        SpringApplication application = new SpringApplication(Object.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        assertThatThrownBy(() -> application.run("--spring.config.additional-location=file:" + folder))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("is a folder, not a file");
    }

    @Test
    void aMissingFileAlreadyStopsTheStart() {
        SpringApplication application = new SpringApplication(Object.class);
        application.setWebApplicationType(WebApplicationType.NONE);
        assertThatThrownBy(() -> application.run(
                "--spring.config.additional-location=file:" + dir.resolve("missing.yml")))
                .hasStackTraceContaining("cannot be found");
    }
}
