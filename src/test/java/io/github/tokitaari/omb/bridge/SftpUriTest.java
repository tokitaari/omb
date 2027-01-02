package io.github.tokitaari.omb.bridge;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import io.github.tokitaari.omb.config.EndpointDefinition;
import io.github.tokitaari.omb.config.SftpConnection;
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
    }

    /** T-401 */
    @Test
    void theRouteGetsEachPasswordUnchangedOrRefusesIt() throws Exception {
        EndpointDefinition endpoint = new EndpointDefinition(EndpointType.SFTP, null, null, null, null, "c", "/in",
                null, null);
        try (var camel = new org.apache.camel.impl.DefaultCamelContext()) {
            camel.getRegistry().bind("mina-sftp", new AbsolutePathSftpComponent());
            for (String password : new String[] {"a}}b", "${x}", "#1", "a#bean:x", "{x}", "a)", "a&b%20"}) {
                var configuration = (org.apache.camel.component.file.remote.RemoteFileConfiguration) camel.getEndpoint(
                        SftpUri.of(connection(password), endpoint, camel),
                        org.apache.camel.component.file.GenericFileEndpoint.class).getConfiguration();
                assertThat(configuration.getPassword()).isEqualTo(password);
            }
            for (String password : new String[] {"a{{x}}b", "a{{b", "a{{?x}}", "$simple{1}", "#bean:x",
                    "#valueAs(java.lang.String):changed", "#autowired", "a)&b}&c"}) {
                assertThatThrownBy(() -> SftpUri.of(connection(password), endpoint, camel)).as(password)
                        .hasMessageStartingWith("the sftp password ").hasMessageNotContaining(password);
                // The connection test uses this class. It must not accept a password that the route refuses.
                assertThatThrownBy(() -> new io.github.tokitaari.omb.files.SftpFileShare(connection(password)))
                        .as(password).hasMessageStartingWith("the sftp password ");
            }
        }
    }

    private static SftpConnection connection(String password) {
        return new SftpConnection("localhost", 1, "u", password, null, null,
                "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl");
    }

    /** T-401 */
    @Test
    void anIpv6AddressKeepsItsPort() throws Exception {
        String key = "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl";
        EndpointDefinition endpoint = new EndpointDefinition(EndpointType.SFTP, null, null, null, null, "c", "/in",
                null, null);
        try (var camel = new org.apache.camel.impl.DefaultCamelContext()) {
            camel.getRegistry().bind("mina-sftp", new AbsolutePathSftpComponent());
            for (String host : new String[] {"fd00::1", "[fd00::1]"}) {
                String uri = SftpUri.of(new SftpConnection(host, 2222, "u", "p", null, null, key), endpoint, camel);
                var configuration = (org.apache.camel.component.file.remote.RemoteFileConfiguration)
                        camel.getEndpoint(uri, org.apache.camel.component.file.GenericFileEndpoint.class).getConfiguration();
                assertThat(configuration.getPort()).isEqualTo(2222);
                assertThat(java.net.InetAddress.getByName(configuration.getHost()))
                        .isEqualTo(java.net.InetAddress.getByName("fd00::1"));
            }
        }
    }

    /** T-404 */
    @Test
    void eachDeadLetterGetsANameThatTheFileServerAccepts() {
        for (String name : new String[] {"report_10:30.csv", "nul.txt", "a/b", "../x", ".hidden", "a\\b", "a\u0085\n", "x. ",
                "order?.xml", ".omb-tmp-1", "COM1"}) {
            for (EndpointType type : new EndpointType[] {EndpointType.SMB, EndpointType.SFTP}) {
                String changed = BridgeRoutes.deadLetterFileName(type, name);
                BridgeRoutes.validateFileName(type, changed);
                assertThat(changed).doesNotContain("/", "\u0085").doesNotStartWith(".");
            }
        }
        assertThat(BridgeRoutes.deadLetterFileName(EndpointType.SMB, "report_10:30.csv")).isEqualTo("report_10%3A30.csv");
        assertThat(BridgeRoutes.deadLetterFileName(EndpointType.SMB, "nul.txt")).isEqualTo("%6Eul.txt");
        assertThat(BridgeRoutes.deadLetterFileName(EndpointType.SFTP, "report_10:30.csv")).isEqualTo("report_10:30.csv");
        assertThat(BridgeRoutes.deadLetterFileName(EndpointType.SFTP, "a/b")).isEqualTo("a%2Fb");
        assertThat(BridgeRoutes.deadLetterFileName(EndpointType.SMB, "März 1,5%.xml")).isEqualTo("März 1,5%.xml");
        // Different names stay different.
        assertThat(BridgeRoutes.deadLetterFileName(EndpointType.SMB, "report_10%3A30.csv")).isEqualTo("report_10%253A30.csv");
        assertThat(BridgeRoutes.deadLetterFileName(EndpointType.SFTP, "a%2Fb")).isEqualTo("a%252Fb");
        assertThat(BridgeRoutes.deadLetterFileName(EndpointType.SFTP, "100%.zip")).isEqualTo("100%.zip");
    }

    /** T-404 */
    @Test
    void aLongDeadLetterNameIsCutAndStaysDifferent() {
        String fits = "b".repeat(242) + ".xml";
        assertThat(BridgeRoutes.deadLetterFileName(EndpointType.SFTP, fits)).isEqualTo(fits);
        for (String start : new String[] {"../".repeat(7) + "b".repeat(220), "ä".repeat(125), "\uD83D\uDE00".repeat(62)}) {
            String one = BridgeRoutes.deadLetterFileName(EndpointType.SMB, start + "1.xml");
            String two = BridgeRoutes.deadLetterFileName(EndpointType.SMB, start + "2.xml");
            assertThat(one).isNotEqualTo(two).endsWith(".xml").doesNotContain("\uFFFD", "?");
            assertThat((".omb-tmp-" + one).getBytes(java.nio.charset.StandardCharsets.UTF_8).length).isBetween(250, 255);
            BridgeRoutes.validateFileName(EndpointType.SMB, one);
        }
        // A file can already have the name that the bridge makes for a different file.
        for (String name : new String[] {"a".repeat(247) + ".xml", "a".repeat(260), "a".repeat(247) + ".xml."}) {
            for (EndpointType type : new EndpointType[] {EndpointType.SMB, EndpointType.SFTP}) {
                String cut = BridgeRoutes.deadLetterFileName(type, name);
                assertThat(cut).contains("~");
                assertThat(BridgeRoutes.deadLetterFileName(type, cut)).isNotEqualTo(cut);
            }
        }
        String made = "~0f8fad5b-d9cb-469f-a165-70867728950e";
        assertThat(BridgeRoutes.deadLetterFileName(EndpointType.SFTP, "a" + made + ".xml"))
                .isEqualTo("a%7E" + made.substring(1) + ".xml");
        assertThat(BridgeRoutes.deadLetterFileName(EndpointType.SFTP, "a%7E" + made.substring(1) + ".xml"))
                .isEqualTo("a%257E" + made.substring(1) + ".xml");
        assertThat(BridgeRoutes.deadLetterFileName(EndpointType.SFTP, made + ".x" + made))
                .isEqualTo(made + ".x%7E" + made.substring(1));
        assertThat(BridgeRoutes.deadLetterFileName(EndpointType.SFTP, "a~1.xml")).isEqualTo("a~1.xml");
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
