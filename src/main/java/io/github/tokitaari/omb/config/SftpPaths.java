package io.github.tokitaari.omb.config;

import java.util.ArrayList;
import java.util.List;

/**
 * The directories of SFTP endpoints. A path that starts with {@code /} is absolute. Other paths
 * start in the directory in which the server puts the user after the login.
 */
public final class SftpPaths {

    private SftpPaths() {
    }

    /**
     * The directory without unnecessary slashes and {@code .} parts. Empty means the login directory.
     *
     * @throws IllegalArgumentException if the path has a {@code ..} part or a character that the bridge cannot use
     */
    public static String normalize(String directory) {
        if (directory.chars().anyMatch(c -> c == '\\' || Character.isISOControl(c))) {
            throw new IllegalArgumentException("sftp directory '" + directory
                    + "' contains a backslash or a control character; write '/' between the directories");
        }
        // Camel reads the text after a question mark as settings, also when it is encoded.
        if (directory.contains("?")) {
            throw new IllegalArgumentException("sftp directory '" + directory + "' must not contain '?'");
        }
        List<String> parts = new ArrayList<>();
        for (String part : directory.trim().split("/")) {
            if (part.equals("..")) {
                throw new IllegalArgumentException("sftp directory '" + directory + "' must not contain '..'");
            }
            if (!part.isEmpty() && !part.equals(".")) {
                parts.add(part);
            }
        }
        return (directory.trim().startsWith("/") ? "/" : "") + String.join("/", parts);
    }
}
