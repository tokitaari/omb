package io.github.tokitaari.omb.ui.branding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;

import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The web UI with a full customer branding: login page, pages after login, theme style sheet and
 * files from the assets folder. See docs/testing/test-catalog.md (T-115, T-116, T-120).
 */
@SpringBootTest(properties = {
        "omb.branding.title=ACME Message Hub",
        "omb.branding.show-title-with-logo=false",
        "omb.branding.logo=logo.svg",
        "omb.branding.logo-dark=logo-dark.svg",
        "omb.branding.favicon=favicon.png",
        "omb.branding.custom-css=custom.css",
        "omb.branding.colors.primary=#c8102e",
        "omb.branding.colors.nav-background=#1a1a1a",
        "omb.branding.colors-dark.primary=#ff6b81",
        "omb.branding.mode=dark",
        "omb.branding.font.family=Inter",
        "omb.branding.font.regular=inter-regular.woff2",
        "omb.branding.footer.text=ACME Corp · IT Operations",
        "omb.branding.footer.links[0].label=Support",
        "omb.branding.footer.links[0].url=https://support.acme.example/omb?a=1&b=2",
        "omb.branding.footer.powered-by=true",
        "omb.branding.footer.logo=group.svg",
        "omb.branding.footer.logo-alt=Member of the Example Group",
        "omb.branding.footer.logo-url=https://group.example",
        "omb.branding.login.welcome-text=Only for ACME operators. <b>not bold</b>",
        "omb.branding.environment.label=PROD",
        "omb.branding.environment.color=#b3261e"
})
@AutoConfigureMockMvc
@DirtiesContext
class BrandingIT {

    private static final String SVG = "<svg xmlns=\"http://www.w3.org/2000/svg\"><script>alert(1)</script></svg>";
    private static final Path ASSETS = assets();

    @Autowired
    MockMvc mvc;

    private static Path assets() {
        try {
            Path dir = Files.createTempDirectory("omb-branding");
            Files.writeString(dir.resolve("logo.svg"), SVG);
            Files.writeString(dir.resolve("logo-dark.svg"), SVG);
            Files.writeString(dir.resolve("group.svg"), SVG);
            Files.write(dir.resolve("favicon.png"), new byte[] {(byte) 0x89, 'P', 'N', 'G'});
            Files.writeString(dir.resolve("custom.css"), ".nav { border-bottom: 3px solid gold; }");
            Files.write(dir.resolve("inter-regular.woff2"), new byte[] {'w', 'O', 'F', '2'});
            Files.writeString(dir.resolve("other.txt"), "not configured");
            return dir;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
        registry.add("omb.branding.assets-dir", ASSETS::toString);
    }

    // T-115 Login page and pages after login carry the branding
    @Test
    void loginPageAndPagesAfterLoginShowTheCustomerBranding() throws Exception {
        String login = mvc.perform(get("/login")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(login)
                .contains("<title>[PROD] Log in · ACME Message Hub</title>")
                .contains("<html lang=\"en\" data-theme=\"dark\">")
                .containsPattern("<link rel=\"icon\" href=\"/branding/assets/favicon\\.png\\?v=[0-9a-f]{12}\"")
                .containsPattern("<link rel=\"stylesheet\" href=\"/branding/theme\\.css\\?v=[0-9a-f]{12}\">")
                .containsPattern("<link rel=\"stylesheet\" href=\"/branding/assets/custom\\.css\\?v=[0-9a-f]{12}\">")
                // T-120: mode dark shows the dark logo, without a <picture> for the system setting.
                .containsPattern("<img class=\"logo\" src=\"/branding/assets/logo-dark\\.svg\\?v=[0-9a-f]{12}\" "
                        + "alt=\"ACME Message Hub\">")
                .doesNotContain("<picture>")
                .contains("<h1>ACME Message Hub</h1>")
                .contains("<span class=\"env\">PROD</span>")
                // Texts are escaped, never rendered as HTML.
                .contains("Only for ACME operators. &lt;b&gt;not bold&lt;/b&gt;")
                .doesNotContain("Open Message Bridge</h1>");

        String overview = mvc.perform(get("/").with(user("vera").roles("VIEWER"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(overview)
                .contains("<title>[PROD] Overview · ACME Message Hub</title>")
                .containsPattern("<a class=\"brand\" href=\"/\"><img class=\"logo\" src=\"/branding/assets/logo-dark"
                        + "\\.svg\\?v=[0-9a-f]{12}\" alt=\"ACME Message Hub\"></a>")
                .contains("<span class=\"env\">PROD</span>")
                .contains("<footer class=\"footer\">", "ACME Corp · IT Operations",
                        "<a href=\"https://support.acme.example/omb?a=1&amp;b=2\" rel=\"noopener\">Support</a>",
                        "Powered by Open Message Bridge")
                // T-119: the footer logo follows the text, linked, with alt text and tooltip.
                .containsPattern("ACME Corp · IT Operations</span>\\s*<a class=\"footer-logo\" "
                        + "href=\"https://group.example\" rel=\"noopener\"><img src=\"/branding/assets/group\\.svg"
                        + "\\?v=[0-9a-f]{12}\" alt=\"Member of the Example Group\" "
                        + "title=\"Member of the Example Group\"></a>")
                // T-120: without footer.logo-dark the footer keeps its light logo in dark mode.
                .doesNotContain("<picture>");

        String css = mvc.perform(get("/branding/theme.css")).andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "text/css;charset=UTF-8"))
                .andReturn().getResponse().getContentAsString();
        assertThat(css).contains("--primary:#c8102e;", "--nav-bg:#1a1a1a;", "--primary:#ff6b81;", "--env-bg:#b3261e;",
                "font-family:\"Inter\"");
    }

    // T-116 Only the configured files are served, also before login, and SVG cannot run scripts
    @Test
    void onlyConfiguredFilesAreServedAndSvgCannotRunScripts() throws Exception {
        String svg = mvc.perform(get("/branding/assets/logo.svg")).andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "image/svg+xml"))
                .andExpect(header().string("X-Content-Type-Options", "nosniff"))
                .andExpect(header().string("Content-Security-Policy",
                        "default-src 'none'; style-src 'unsafe-inline'; img-src data:; sandbox"))
                .andExpect(header().string("Cache-Control", "max-age=86400, public"))
                .andReturn().getResponse().getContentAsString();
        assertThat(svg).isEqualTo(SVG);
        mvc.perform(get("/branding/assets/favicon.png")).andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "image/png"));
        mvc.perform(get("/branding/assets/inter-regular.woff2")).andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "font/woff2"));
        mvc.perform(get("/branding/assets/custom.css")).andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "text/css;charset=UTF-8"));
        mvc.perform(get("/branding/assets/other.txt")).andExpect(status().isNotFound());
        mvc.perform(get("/branding/assets/..%2Fetc%2Fpasswd")).andExpect(status().is4xxClientError());
    }
}
