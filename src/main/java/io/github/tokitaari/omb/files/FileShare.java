package io.github.tokitaari.omb.files;

import java.time.Instant;
import java.util.List;

import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.OmbProperties;

/**
 * An open connection to the file server of an SMB or SFTP endpoint. The routes use the components
 * of Camel. This interface is for the work next to the routes: dead letters, old moved files and
 * the connection test. Paths have {@code /} between the directories.
 */
public interface FileShare extends AutoCloseable {

    /**
     * A file or a folder in a directory.
     *
     * @param written the time of the last write
     * @param changed the time of the last change, also of the name; the same as {@code written} if the
     *                server does not give it
     * @param link    whether it is a symbolic link. An SMB server follows links itself and does not show them
     */
    record Entry(String name, boolean folder, Instant written, Instant changed, boolean link) {
    }

    /** Whether the folder exists. The empty path is the start directory of the connection. */
    boolean folderExists(String path);

    /** Whether the path is a file. A symbolic link is not a file, because its target can be in another folder. */
    boolean fileExists(String path);

    /** The files and folders in the folder, without {@code .} and {@code ..}. */
    List<Entry> list(String path);

    /** The content of the file. */
    byte[] read(String path);

    /** The time of the last write of the file. */
    Instant written(String path);

    /** Deletes the file. */
    void delete(String path);

    /** Deletes the folder with its content. */
    void deleteFolder(String path);

    @Override
    void close();

    /** Connects to the file server of an SMB or SFTP endpoint. */
    static FileShare open(OmbProperties config, EndpointDefinition endpoint) {
        return switch (endpoint.type()) {
            case SMB -> new SmbFileShare(config.smb().get(endpoint.connection()));
            case SFTP -> new SftpFileShare(config.sftp().get(endpoint.connection()));
            case IBMMQ, RABBITMQ, SERVICEBUS -> throw new IllegalArgumentException(
                    endpoint.type() + " endpoints have no files");
        };
    }

    /** The directory of the endpoint as a path of this interface. */
    static String directory(EndpointDefinition endpoint) {
        return switch (endpoint.type()) {
            case SMB -> endpoint.directory().replace('\\', '/').replaceAll("^/+|/+$", "");
            case SFTP -> io.github.tokitaari.omb.config.SftpPaths.normalize(endpoint.directory());
            case IBMMQ, RABBITMQ, SERVICEBUS -> throw new IllegalArgumentException(
                    endpoint.type() + " endpoints have no directory");
        };
    }

    /** The path of a file or folder in a directory. */
    static String join(String directory, String name) {
        return directory.isEmpty() || directory.endsWith("/") ? directory + name : directory + "/" + name;
    }
}
