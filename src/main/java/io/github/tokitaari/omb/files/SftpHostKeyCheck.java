package io.github.tokitaari.omb.files;

import java.net.SocketAddress;
import java.security.PublicKey;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import io.github.tokitaari.omb.config.SftpConnection;
import io.github.tokitaari.omb.config.SftpHostKeys.HostKey;
import org.apache.sshd.client.keyverifier.ServerKeyVerifier;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Accepts an SFTP server only when it has one of the keys in the setting {@code host-key}. Without
 * this check, another computer can take the place of the server and read the files and the password.
 */
public final class SftpHostKeyCheck implements ServerKeyVerifier {

    private static final Logger LOG = LoggerFactory.getLogger(SftpHostKeyCheck.class);

    /** The last logged refusal for each server with its configured keys, for all checks of the bridge. */
    private static final Map<String, String> LOGGED = new ConcurrentHashMap<>();

    private final String server;
    private final List<HostKey> expected;
    private volatile String refusal;

    public SftpHostKeyCheck(SftpConnection connection) {
        this.server = connection.host() + ":" + connection.port();
        this.expected = connection.hostKeys();
    }

    /**
     * The signature algorithms for the configured keys. The bridge offers only these, so a server with
     * more than one key shows the key that the configuration has.
     */
    public List<String> algorithms() {
        return expected.stream().map(HostKey::type).distinct()
                .flatMap(type -> type.equals("ssh-rsa") ? java.util.stream.Stream.of("rsa-sha2-512", "rsa-sha2-256")
                        : java.util.stream.Stream.of(type))
                .toList();
    }

    @Override
    public boolean verifyServerKey(ClientSession session, SocketAddress address, PublicKey key) {
        String settings = server + " " + String.join(",", expected.stream().map(HostKey::fingerprint).toList());
        if (expected.stream().anyMatch(known -> KeyUtils.compareKeys(known.key(), key))) {
            LOGGED.remove(settings);
            refusal = null;
            return true;
        }
        String text = "the SFTP server " + server + " has the key " + KeyUtils.getKeyType(key) + " "
                + KeyUtils.getFingerPrint(key) + ", but host-key has "
                + String.join(", ", expected.stream().map(k -> k.type() + " " + k.fingerprint()).toList())
                + ". Ask the operator of the server before you change host-key";
        if (!text.equals(LOGGED.put(settings, text))) {
            // Only one time for each key, because sources and the health check connect again and again.
            LOG.error("Connection refused: {}", text);
        }
        refusal = text;
        return false;
    }

    /** Why the last connection was refused, or null if the key was correct. */
    public String refusal() {
        return refusal;
    }
}
