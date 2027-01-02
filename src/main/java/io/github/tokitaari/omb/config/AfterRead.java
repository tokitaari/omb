package io.github.tokitaari.omb.config;

/** What happens to a file on an SMB or SFTP source after it was delivered. */
public enum AfterRead {
    /** Move it to the {@code .done} subdirectory (default), keeping an audit trail. */
    MOVE,
    /** Delete it. */
    DELETE
}
