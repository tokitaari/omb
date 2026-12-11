package io.github.tokitaari.omb.deadletter;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;
import io.github.tokitaari.omb.config.SmbConnection;

/**
 * Dead letters as files in a directory of an SMB share; the file name is the id. A file carries no
 * route, so the directory is never shared (see DeadLetterSharing).
 */
class SmbDeadLetterStore implements DeadLetterStore {

    private final SmbConnection connection;
    private final String directory;

    SmbDeadLetterStore(SmbConnection connection, String directory) {
        this.connection = connection;
        this.directory = directory.replace('/', '\\').replaceAll("^\\\\+|\\\\+$", "");
    }

    @Override
    public List<DeadLetter> list(int limit) {
        return withShare(share -> {
            if (!share.folderExists(directory)) {
                return List.of();
            }
            List<DeadLetter> result = new ArrayList<>();
            for (FileIdBothDirectoryInformation file : files(share)) {
                if (result.size() >= limit) {
                    break;
                }
                result.add(read(share, file.getFileName()));
            }
            return result;
        });
    }

    @Override
    public int countUnassigned() {
        return 0;
    }

    @Override
    public boolean take(String id, Action action) throws Exception {
        DeadLetterStore.checkId(id);
        try {
            return withShare(share -> {
                if (!share.folderExists(directory) || !share.fileExists(path(id))) {
                    return false;
                }
                try {
                    action.accept(read(share, id));
                } catch (Exception e) {
                    throw new ActionFailed(e);
                }
                share.rm(path(id));
                return true;
            });
        } catch (ActionFailed e) {
            throw (Exception) e.getCause();
        }
    }

    /** Regular, non-hidden files, oldest first. */
    private List<FileIdBothDirectoryInformation> files(DiskShare share) {
        return share.list(directory).stream()
                .filter(f -> (f.getFileAttributes() & FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue()) == 0)
                .filter(f -> !f.getFileName().startsWith("."))
                .sorted(Comparator.comparing((FileIdBothDirectoryInformation f) -> f.getChangeTime().toEpochMillis())
                        .thenComparing(FileIdBothDirectoryInformation::getFileName))
                .toList();
    }

    private DeadLetter read(DiskShare share, String name) {
        try (File file = share.openFile(path(name), EnumSet.of(AccessMask.GENERIC_READ), null,
                SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null);
                InputStream in = file.getInputStream()) {
            java.time.Instant written = java.time.Instant.ofEpochMilli(
                    file.getFileInformation().getBasicInformation().getLastWriteTime().toEpochMillis());
            return new DeadLetter(name, in.readAllBytes(), true, Map.of(), written);
        } catch (IOException e) {
            throw new IllegalStateException("cannot read dead letter " + name, e);
        }
    }

    private String path(String name) {
        return directory.isEmpty() ? name : directory + "\\" + name;
    }

    private <T> T withShare(java.util.function.Function<DiskShare, T> work) {
        try (SMBClient client = new SMBClient();
                Connection smb = client.connect(connection.host(), connection.port())) {
            Session session = smb.authenticate(new AuthenticationContext(connection.username(),
                    connection.password().toCharArray(), connection.domain()));
            try (DiskShare share = (DiskShare) session.connectShare(connection.share())) {
                return work.apply(share);
            }
        } catch (IOException e) {
            throw new IllegalStateException("cannot access SMB share " + connection, e);
        }
    }

    private static final class ActionFailed extends RuntimeException {
        ActionFailed(Exception cause) {
            super(cause);
        }
    }
}
