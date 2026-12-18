package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.EndpointType;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.config.SmbConnection;
import org.junit.jupiter.api.Test;

/**
 * An SMB source reads a file only when it did not change for {@code stable-for} (default 1 s). It
 * waits long enough for that. See docs/testing/test-catalog.md (T-72).
 * <p>
 * An SMB endpoint uses the SMB client settings of the bridge, which switch off directory leases.
 * With directory leases, the client gave old directory listings (T-216).
 * <p>
 * A delivered file goes to a folder for each day under {@code .done}, so no folder grows without
 * limit. Samba renames into a big folder slowly (T-219).
 */
class SmbSourceUriTest {

    private final BridgeRoutes routes = new BridgeRoutes(new OmbProperties(List.of(), Map.of("nas",
            new SmbConnection("nas", null, "Shared", "omb", "secret", null))), null, null, null, null, null, null);

    private static EndpointDefinition source(Duration stableFor) {
        return new EndpointDefinition(EndpointType.SMB, null, null, null, null, "nas", "in", null, null, stableFor, null);
    }

    @Test
    void defaultsToOneSecond() {
        assertThat(routes.sourceUri(source(null)))
                .contains("readLock=changed", "readLockMinAge=1000", "readLockTimeout=11000");
    }

    @Test
    void usesTheConfiguredTimeAndALongerLockTimeout() {
        // With a lock timeout shorter than the minimum age, Camel never reads the file.
        assertThat(routes.sourceUri(source(Duration.ofSeconds(30))))
                .contains("readLockMinAge=30000", "readLockTimeout=40000");
    }

    /** T-216 */
    @Test
    void usesTheSmbClientSettingsOfTheBridge() {
        assertThat(routes.sourceUri(source(null))).contains("&smbConfig=#" + SmbClientSettings.BEAN_NAME);
    }

    /** T-216 */
    @Test
    void theSmbClientSettingsSwitchOffDirectoryLeasesAndKeepTheCamelTimeouts() {
        com.hierynomus.smbj.SmbConfig config = SmbClientSettings.smbConfig();
        assertThat(config.isDirectoryLeasingEnabled()).isFalse();
        assertThat(config.getReadTimeout()).isEqualTo(60_000);
        assertThat(config.getWriteTimeout()).isEqualTo(60_000);
        assertThat(config.getTransactTimeout()).isEqualTo(60_000);
        assertThat(config.getSocketFactory())
                .isInstanceOf(com.hierynomus.protocol.commons.socket.ProxySocketFactory.class);
    }

    /** T-219 */
    @Test
    void movesDeliveredFilesToAFolderForEachDay() {
        assertThat(routes.sourceUri(source(null)))
                .contains("&move=.done/${date:now:yyyy-MM-dd}/${file:name}")
                .doesNotContain("delete=true");
    }

    /** T-219 */
    @Test
    void deletesDeliveredFilesWithAfterReadDelete() {
        EndpointDefinition deleting = new EndpointDefinition(EndpointType.SMB, null, null, null, null, "nas", "in",
                null, io.github.tokitaari.omb.config.AfterRead.DELETE);
        assertThat(routes.sourceUri(deleting)).contains("&delete=true").doesNotContain("move=");
    }
}
