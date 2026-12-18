package io.github.tokitaari.omb.config;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;

/**
 * Stops the start when spring.config.location or spring.config.additional-location names a folder
 * where a file is necessary. Spring Boot skips such a folder without an error. This occurs when
 * "docker run -v" mounts a host file that does not exist. Then Docker creates an empty folder in its
 * place. Without the check, the bridge starts without the settings of that file (for example
 * without a user who can log in). Spring Boot itself already stops the start for a missing file.
 * <p>
 * Not checked: locations marked {@code optional:}, locations that end in "/" (folders on purpose),
 * patterns with "*", and locations that are not files (such as {@code classpath:}).
 */
public class ConfigLocationCheck implements EnvironmentPostProcessor, Ordered {

    private static final List<String> PROPERTIES = List.of("spring.config.location",
            "spring.config.additional-location");

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Binder binder = Binder.get(environment);
        for (String property : PROPERTIES) {
            String value = binder.bind(property, String.class).orElse("");
            for (String location : value.split("[,;]")) {
                Path folder = folderInPlaceOfFile(location.trim());
                if (folder != null) {
                    throw new IllegalStateException(property + " names " + folder
                            + ", which is a folder, not a file. With docker run -v, Docker creates an empty"
                            + " folder when the mounted file does not exist on the host: check the path of"
                            + " the file (run the command from the folder that holds it, or give its full"
                            + " path).");
                }
            }
        }
    }

    private static Path folderInPlaceOfFile(String location) {
        if (location.isEmpty() || location.startsWith("optional:") || location.endsWith("/")
                || location.contains("*")) {
            return null;
        }
        String path;
        if (location.startsWith("file:")) {
            path = location.substring("file:".length());
        } else if (location.contains(":") && !location.matches("^[A-Za-z]:[\\\\/].*")) {
            return null;
        } else {
            path = location;
        }
        Path candidate = Path.of(path);
        return Files.isDirectory(candidate) ? candidate : null;
    }

    /** Before Spring Boot reads the configuration files. */
    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE + 20;
    }
}
