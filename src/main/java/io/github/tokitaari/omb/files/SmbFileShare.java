package io.github.tokitaari.omb.files;

import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.EnumSet;
import java.util.List;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.msdtyp.FileTime;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.session.Session;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;
import io.github.tokitaari.omb.bridge.SmbClientSettings;
import io.github.tokitaari.omb.config.SmbConnection;

/** The files of an SMB share. */
final class SmbFileShare implements FileShare {

    private final SMBClient client = new SMBClient(SmbClientSettings.smbConfig());
    private final DiskShare share;

    SmbFileShare(SmbConnection connection) {
        try {
            Session session = client.connect(connection.host(), connection.port()).authenticate(
                    new AuthenticationContext(connection.username(), connection.password().toCharArray(),
                            connection.domain()));
            this.share = (DiskShare) session.connectShare(connection.share());
        } catch (IOException e) {
            client.close();
            throw new IllegalStateException("cannot access SMB share " + connection, e);
        } catch (RuntimeException e) {
            client.close();
            throw e;
        }
    }

    @Override
    public boolean folderExists(String path) {
        return path.isEmpty() || share.folderExists(smb(path));
    }

    @Override
    public boolean fileExists(String path) {
        return share.fileExists(smb(path));
    }

    @Override
    public List<Entry> list(String path) {
        return share.list(smb(path)).stream()
                .filter(f -> !f.getFileName().equals(".") && !f.getFileName().equals(".."))
                .map(f -> new Entry(f.getFileName(),
                        (f.getFileAttributes() & FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue()) != 0,
                        instant(f.getLastWriteTime()), instant(f.getChangeTime()), false))
                .toList();
    }

    @Override
    public byte[] read(String path) {
        try (File file = open(path); InputStream in = file.getInputStream()) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException("cannot read SMB file " + path, e);
        }
    }

    @Override
    public Instant written(String path) {
        try (File file = open(path)) {
            return instant(file.getFileInformation().getBasicInformation().getLastWriteTime());
        }
    }

    @Override
    public void delete(String path) {
        share.rm(smb(path));
    }

    @Override
    public void deleteFolder(String path) {
        share.rmdir(smb(path), true);
    }

    @Override
    public void close() {
        // Closes the connection, its session and the share.
        client.close();
    }

    private File open(String path) {
        return share.openFile(smb(path), EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN, null);
    }

    private static Instant instant(FileTime time) {
        return Instant.ofEpochMilli(time.toEpochMillis());
    }

    private static String smb(String path) {
        return path.replace('/', '\\');
    }
}
