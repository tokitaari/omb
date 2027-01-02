package io.github.tokitaari.omb.files;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

import io.github.tokitaari.omb.config.SftpConnection;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.NamedFactory;
import org.apache.sshd.common.config.keys.FilePasswordProvider;
import org.apache.sshd.common.signature.BuiltinSignatures;
import org.apache.sshd.common.signature.Signature;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.apache.sshd.core.CoreModuleProperties;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;

/** The files of an SFTP server. */
public final class SftpFileShare implements FileShare {

    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(10);

    private final SshClient ssh;
    private final SftpClient sftp;

    /** Connects to the server and signs in. */
    public SftpFileShare(SftpConnection connection) {
        connection.checkCredentials();
        SftpHostKeyCheck hostKeys = new SftpHostKeyCheck(connection);
        ssh = SshClient.setUpDefaultClient();
        // Only the settings of the bridge count, not the SSH files of the user that runs it.
        ssh.setHostConfigEntryResolver(org.apache.sshd.client.config.hosts.HostConfigEntryResolver.EMPTY);
        ssh.setKeyIdentityProvider(org.apache.sshd.common.keyprovider.KeyIdentityProvider.EMPTY_KEYS_PROVIDER);
        ssh.setServerKeyVerifier(hostKeys);
        List<NamedFactory<Signature>> signatures = new ArrayList<>();
        hostKeys.algorithms().forEach(name -> signatures.add(BuiltinSignatures.fromFactoryName(name)));
        // A server that stops its answers must not block the caller without end.
        CoreModuleProperties.HEARTBEAT_INTERVAL.set(ssh, Duration.ofSeconds(5));
        CoreModuleProperties.HEARTBEAT_NO_REPLY_MAX.set(ssh, 2);
        List<NamedFactory<Signature>> all = List.copyOf(ssh.getSignatureFactories());
        ssh.setSignatureFactories(signatures);
        ssh.start();
        try {
            ClientSession session = ssh.connect(connection.username(), connection.host(), connection.port())
                    .verify(CONNECT_TIMEOUT).getSession();
            addIdentities(session, connection);
            session.setUserAuthFactoriesNameList("publickey,password,keyboard-interactive");
            this.sftp = signIn(session, all);
        } catch (IOException | GeneralSecurityException | RuntimeException e) {
            ssh.stop();
            String refused = hostKeys.refusal();
            throw new IllegalStateException(refused != null ? refused
                    : "cannot connect to the SFTP server " + connection + ": " + e.getMessage(), e);
        }
    }

    private static SftpClient signIn(ClientSession session, List<NamedFactory<Signature>> all) throws IOException {
        session.waitFor(java.util.EnumSet.of(ClientSession.ClientSessionEvent.WAIT_AUTH,
                ClientSession.ClientSessionEvent.CLOSED), CONNECT_TIMEOUT);
        // The host key limits the algorithms only for the server, not for the key of the user.
        session.setSignatureFactories(all);
        session.auth().verify(CONNECT_TIMEOUT);
        return SftpClientFactory.instance().createSftpClient(session);
    }

    private static void addIdentities(ClientSession session, SftpConnection connection)
            throws IOException, GeneralSecurityException {
        if (connection.privateKey() != null && !connection.privateKey().isBlank()) {
            Path file = Path.of(connection.privateKey());
            try (InputStream in = Files.newInputStream(file)) {
                var keys = SecurityUtils.loadKeyPairIdentities(session, () -> file.toString(), in,
                        connection.privateKeyPassword().isEmpty() ? null
                                : FilePasswordProvider.of(connection.privateKeyPassword()));
                if (keys == null) {
                    throw new IOException("no private key in " + file);
                }
                keys.forEach(session::addPublicKeyIdentity);
            }
        }
        if (!connection.password().isEmpty()) {
            session.addPasswordIdentity(connection.password());
        }
    }

    @Override
    public boolean folderExists(String path) {
        SftpClient.Attributes attributes = attributes(path, true);
        return attributes != null && attributes.isDirectory();
    }

    @Override
    public boolean fileExists(String path) {
        SftpClient.Attributes attributes = attributes(path, false);
        return attributes != null && attributes.isRegularFile();
    }

    private SftpClient.Attributes attributes(String path, boolean followLink) {
        return run(path, () -> {
            try {
                return followLink ? sftp.stat(server(path)) : sftp.lstat(server(path));
            } catch (SftpException e) {
                if (e.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE) {
                    return null;
                }
                throw e;
            }
        });
    }

    @Override
    public List<Entry> list(String path) {
        return run(path, () -> {
            List<Entry> entries = new ArrayList<>();
            for (SftpClient.DirEntry entry : sftp.readEntries(server(path))) {
                String name = entry.getFilename();
                if (!name.equals(".") && !name.equals("..")) {
                    Instant time = time(entry.getAttributes());
                    entries.add(new Entry(name, entry.getAttributes().isDirectory(), time, time,
                            entry.getAttributes().isSymbolicLink()));
                }
            }
            return entries;
        });
    }

    @Override
    public byte[] read(String path) {
        return run(path, () -> {
            try (InputStream in = sftp.read(server(path))) {
                return in.readAllBytes();
            }
        });
    }

    @Override
    public Instant written(String path) {
        return run(path, () -> time(sftp.stat(server(path))));
    }

    @Override
    public void delete(String path) {
        run(path, () -> {
            sftp.remove(server(path));
            return null;
        });
    }

    @Override
    public void deleteFolder(String path) {
        for (Entry entry : list(path)) {
            // A link to a folder is not a folder here. Thus the bridge deletes the link, not its target.
            if (entry.folder()) {
                deleteFolder(FileShare.join(path, entry.name()));
            } else {
                delete(FileShare.join(path, entry.name()));
            }
        }
        run(path, () -> {
            sftp.rmdir(server(path));
            return null;
        });
    }

    @Override
    public void close() {
        ssh.stop();
    }

    private static Instant time(SftpClient.Attributes attributes) {
        return attributes.getModifyTime() == null ? Instant.EPOCH : attributes.getModifyTime().toInstant();
    }

    private static String server(String path) {
        return path.isEmpty() ? "." : path;
    }

    private interface Work<T> {
        T run() throws IOException;
    }

    private static <T> T run(String path, Work<T> work) {
        try {
            return work.run();
        } catch (IOException e) {
            throw new IllegalStateException("SFTP access to '" + path + "' failed: " + e.getMessage(), e);
        }
    }
}
