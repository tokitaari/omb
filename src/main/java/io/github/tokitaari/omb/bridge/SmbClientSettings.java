package io.github.tokitaari.omb.bridge;

import java.util.concurrent.TimeUnit;

import com.hierynomus.protocol.commons.socket.ProxySocketFactory;
import com.hierynomus.smbj.SmbConfig;

/**
 * The settings of the SMB client that the SMB sources and targets of the routes use.
 * <p>
 * Directory leases are off. With a lease, the SMB client (smbj 0.15) keeps a directory listing in
 * memory until the server breaks the lease. In the load test of 2026-12-17 with Samba 4.23, the
 * client then gave old listings. The routes waited the read-lock timeout for files that they had
 * already moved. They did not see new files for up to 13 minutes. Without a lease, each poll reads
 * the directory from the server. The other values are the defaults of Camel.
 */
public final class SmbClientSettings {

    /** The name of the bean; the SMB endpoint URIs refer to it with {@code smbConfig=#ombSmbConfig}. */
    public static final String BEAN_NAME = "ombSmbConfig";

    private static final int CONNECT_TIMEOUT_MILLIS = 5_000;
    private static final int TIMEOUT_MILLIS = 60_000;

    private SmbClientSettings() {
    }

    /** The SMB client settings, with directory leases off. */
    public static SmbConfig smbConfig() {
        return SmbConfig.builder()
                .withDirectoryLeasingEnabled(false)
                .withSocketFactory(new ProxySocketFactory(CONNECT_TIMEOUT_MILLIS))
                .withReadTimeout(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                .withWriteTimeout(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                .withTransactTimeout(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
                .build();
    }
}
