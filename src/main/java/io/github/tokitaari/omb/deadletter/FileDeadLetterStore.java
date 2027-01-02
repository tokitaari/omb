package io.github.tokitaari.omb.deadletter;

import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import io.github.tokitaari.omb.files.FileShare;

/**
 * Dead letters as files in a directory of an SMB share or SFTP server; the file name is the id. A
 * file carries no route, so the directory is never shared (see DeadLetterSharing).
 */
class FileDeadLetterStore implements DeadLetterStore {

    private final Supplier<FileShare> shares;
    private final String directory;

    /**
     * @param shares    opens a connection to the file server
     * @param directory the directory as in {@link FileShare#directory}
     */
    FileDeadLetterStore(Supplier<FileShare> shares, String directory) {
        this.shares = shares;
        this.directory = directory;
    }

    @Override
    public List<DeadLetter> list(int limit) {
        try (FileShare share = shares.get()) {
            if (!share.folderExists(directory)) {
                return List.of();
            }
            // Regular, non-hidden files, oldest first. A link can show a file from outside the directory.
            return share.list(directory).stream()
                    .filter(f -> !f.folder() && !f.link() && !f.name().startsWith("."))
                    .sorted(Comparator.comparing(FileShare.Entry::changed).thenComparing(FileShare.Entry::name))
                    .limit(limit)
                    .map(f -> read(share, f.name()))
                    .toList();
        }
    }

    @Override
    public int countUnassigned() {
        return 0;
    }

    @Override
    public Optional<DeadLetter> find(String id) {
        checkName(id);
        try (FileShare share = shares.get()) {
            return share.fileExists(FileShare.join(directory, id)) ? Optional.of(read(share, id)) : Optional.empty();
        }
    }

    /** A file name can have more characters than the id of a queue message, but it must stay in the directory. */
    private static void checkName(String name) {
        if (name == null || name.isBlank() || name.length() > 255 || name.startsWith(".")
                || name.chars().anyMatch(c -> c == '/' || c == '\\' || Character.isISOControl(c))) {
            throw new IllegalArgumentException("invalid dead-letter id");
        }
    }

    @Override
    public boolean take(String id, Action action) throws Exception {
        checkName(id);
        try (FileShare share = shares.get()) {
            String path = FileShare.join(directory, id);
            if (!share.folderExists(directory) || !share.fileExists(path)) {
                return false;
            }
            action.accept(read(share, id));
            share.delete(path);
            return true;
        }
    }

    private DeadLetter read(FileShare share, String name) {
        String path = FileShare.join(directory, name);
        byte[] body = share.read(path);
        return new DeadLetter(name, body, isText(body), Map.of(), share.written(path));
    }

    /** Only valid UTF-8 is text. A resend of other content as text changes its bytes. */
    private static boolean isText(byte[] body) {
        try {
            StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body));
            return true;
        } catch (CharacterCodingException e) {
            return false;
        }
    }
}
