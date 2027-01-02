package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.tokitaari.omb.config.EndpointType;
import org.junit.jupiter.api.Test;

/** Passwords in the URI and the file names of SFTP targets. See docs/testing/test-catalog.md (T-401). */
class SftpUriTest {

    /** T-401 */
    @Test
    void passwordsWithSpecialCharactersStayUnchanged() throws Exception {
        for (String password : new String[] {"a&b=c%20+?#", "ends)", "x)&y", "ends}", "ünï"}) {
            String uri = "mina-sftp:h:22/d?password=" + SftpUri.raw(password) + "&username=" + SftpUri.raw("u");
            var parameters = org.apache.camel.util.URISupport.parseQuery(uri.substring(uri.indexOf('?') + 1), true);
            org.apache.camel.util.URISupport.resolveRawParameterValues(parameters);
            assertThat(parameters).containsEntry("password", password).containsEntry("username", "u");
        }
        assertThatThrownBy(() -> SftpUri.raw("a)&b}&c")).hasMessageContaining("Change the password");
    }

    /** T-401 */
    @Test
    void fileNamesStayInTheTargetDirectory() {
        for (String good : new String[] {"a.txt", "sub/a:b?.txt", "nul.txt", "a*\"<>|"}) {
            assertThatCode(() -> BridgeRoutes.validateFileName(EndpointType.SFTP, good)).as(good)
                    .doesNotThrowAnyException();
        }
        for (String bad : new String[] {null, " ", "/etc/x", "../x", "a/../x", "a//b", "a\\b", "a\nb", ".omb-tmp-x"}) {
            assertThatThrownBy(() -> BridgeRoutes.validateFileName(EndpointType.SFTP, bad)).as(bad)
                    .isInstanceOf(MessageErrorException.class).hasMessageStartingWith("SFTP target file name");
        }
    }
}
