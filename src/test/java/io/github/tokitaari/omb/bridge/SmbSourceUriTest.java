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
 * The wait uses the timer of the bridge, not the clock of the file server (T-251).
 * <p>
 * An SMB endpoint uses the SMB client settings of the bridge, which switch off directory leases.
 * With directory leases, the client gave old directory listings (T-216).
 * <p>
 * A delivered file goes to a folder for each hour in a folder for each day under {@code .done}. Thus
 * no folder grows without limit. Samba renames into a big folder slowly (T-219, T-257).
 */
class SmbSourceUriTest {

    private final BridgeRoutes routes = new BridgeRoutes(new OmbProperties(List.of(), Map.of("nas",
            new SmbConnection("nas", null, "Shared", "omb", "secret", null))), null, null, null, null, null, null, null);

    private static EndpointDefinition source(Duration stableFor) {
        return new EndpointDefinition(EndpointType.SMB, null, null, null, null, "nas", "in", null, null, stableFor, null);
    }

    /** T-251, T-278 */
    @Test
    void usesTheReadLockOfTheBridgeAndNoFileAge() {
        String uri = routes.sourceUri(source(null), "orders");
        assertThat(uri).contains("&exclusiveReadLockStrategy=#" + StableForReadLock.beanName("orders"))
                .contains("&pollStrategy=#" + StableForReadLock.pollStrategyBeanName("orders"))
                .doesNotContain("readLock=changed").doesNotContain("readLockMinAge");
    }

    /** T-216 */
    @Test
    void usesTheSmbClientSettingsOfTheBridge() {
        assertThat(routes.sourceUri(source(null), "orders")).contains("&smbConfig=#" + SmbClientSettings.BEAN_NAME);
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

    /** T-219, T-257 */
    @Test
    void movesDeliveredFilesToAFolderForEachHourOfTheDay() {
        assertThat(routes.sourceUri(source(null), "orders"))
                .contains("&move=.done/${date:now:yyyy-MM-dd/HH}/${file:name}")
                .doesNotContain("delete=true");
    }

    /** T-219 */
    @Test
    void deletesDeliveredFilesWithAfterReadDelete() {
        EndpointDefinition deleting = new EndpointDefinition(EndpointType.SMB, null, null, null, null, "nas", "in",
                null, io.github.tokitaari.omb.config.AfterRead.DELETE);
        assertThat(routes.sourceUri(deleting, "orders")).contains("&delete=true").doesNotContain("move=");
    }
}
