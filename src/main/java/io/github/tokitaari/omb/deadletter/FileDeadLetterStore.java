package io.github.tokitaari.omb.deadletter;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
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
            // Regular, non-hidden files, oldest first.
            return share.list(directory).stream()
                    .filter(f -> !f.folder() && !f.name().startsWith("."))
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
    public boolean take(String id, Action action) throws Exception {
        DeadLetterStore.checkId(id);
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
        return new DeadLetter(name, share.read(path), true, Map.of(), share.written(path));
    }
}
