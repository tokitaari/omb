package io.github.tokitaari.omb.config;

import java.io.IOException;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.List;

import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.config.keys.PublicKeyEntry;

/** Reads the setting {@code host-key} of an SFTP connection. */
public final class SftpHostKeys {

    /** A public key of a server, with its type as SSH writes it, for example {@code ssh-ed25519}. */
    public record HostKey(String type, PublicKey key) {

        /** The fingerprint as {@code ssh-keygen -l} shows it, for example {@code SHA256:...}. */
        public String fingerprint() {
            return KeyUtils.getFingerPrint(key);
        }
    }

    private SftpHostKeys() {
    }

    /**
     * Reads one or more keys, with a comma or a line break between them. Each key has the format of
     * a public key file: type, key in Base64 and an optional comment.
     */
    public static List<HostKey> parse(String text) {
        List<HostKey> keys = new ArrayList<>();
        for (String line : text.split("[,\\r\\n]+")) {
            String entry = line.trim();
            if (entry.isEmpty()) {
                continue;
            }
            String[] parts = entry.split("\\s+");
            PublicKey key = null;
            try {
                PublicKeyEntry parsed = parts.length < 2 ? null
                        : PublicKeyEntry.parsePublicKeyEntry(parts[0] + " " + parts[1]);
                key = parsed == null ? null : parsed.resolvePublicKey(null, null, null);
            } catch (IOException | GeneralSecurityException | RuntimeException e) {
                throw invalid(entry, e);
            }
            if (key == null) {
                throw invalid(entry, null);
            }
            keys.add(new HostKey(KeyUtils.getKeyType(key), key));
        }
        if (keys.isEmpty()) {
            throw invalid(text, null);
        }
        return List.copyOf(keys);
    }

    private static IllegalArgumentException invalid(String entry, Exception cause) {
        String shown = entry.length() > 40 ? entry.substring(0, 40) + "..." : entry;
        return new IllegalArgumentException("host-key '" + shown + "' is not a public key. Write the type and the key,"
                + " for example 'ssh-ed25519 AAAA...', without the host name", cause);
    }
}
