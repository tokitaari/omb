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
 * Dark-mode logos in mode {@code auto}: the browser picks the logo that matches the system setting.
 * See docs/testing/test-catalog.md (T-120).
 */
@SpringBootTest(properties = {
        "omb.branding.title=ACME Message Hub",
        "omb.branding.logo=logo.svg",
        "omb.branding.logo-dark=logo-dark.svg",
        "omb.branding.mode=auto",
        "omb.branding.footer.text=ACME Corp",
        "omb.branding.footer.logo=group.svg",
        "omb.branding.footer.logo-dark=group-dark.svg",
        "omb.branding.footer.logo-alt=Member of the Example Group"
})
@AutoConfigureMockMvc
@DirtiesContext
class BrandingDarkLogoIT {

    private static final String SVG = "<svg xmlns=\"http://www.w3.org/2000/svg\"/>";
    private static final Path ASSETS = assets();

    @Autowired
    MockMvc mvc;

    private static Path assets() {
        try {
            Path dir = Files.createTempDirectory("omb-branding-dark");
            for (String name : new String[] {"logo.svg", "logo-dark.svg", "group.svg", "group-dark.svg"}) {
                Files.writeString(dir.resolve(name), SVG);
            }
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

    // T-120 In mode auto the dark logos are picked by the system's dark setting
    @Test
    void inModeAutoTheBrowserPicksTheDarkLogosWhenTheSystemIsDark() throws Exception {
        String picture = "<picture><source srcset=\"/branding/assets/%s\\.svg\\?v=[0-9a-f]{12}\" "
                + "media=\"\\(prefers-color-scheme: dark\\)\"><img %ssrc=\"/branding/assets/%s\\.svg\\?v=[0-9a-f]{12}\" "
                + "alt=\"%s\"%s></picture>";

        String login = mvc.perform(get("/login")).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(login)
                .contains("<html lang=\"en\">")
                .containsPattern("<div class=\"logo-band\">" + picture.formatted("logo-dark", "class=\"logo\" ", "logo",
                        "ACME Message Hub", "") + "</div>");

        String overview = mvc.perform(get("/").with(user("vera").roles("VIEWER"))).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        assertThat(overview)
                .containsPattern("<a class=\"brand\" href=\"/\">" + picture.formatted("logo-dark", "class=\"logo\" ",
                        "logo", "ACME Message Hub", "") + "ACME Message Hub</a>")
                .containsPattern("<span class=\"footer-logo\">" + picture.formatted("group-dark", "", "group",
                        "Member of the Example Group", " title=\"Member of the Example Group\"") + "</span>");

        // Both dark logos are served before login, like the light ones.
        mvc.perform(get("/branding/assets/logo-dark.svg")).andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "image/svg+xml"));
        mvc.perform(get("/branding/assets/group-dark.svg")).andExpect(status().isOk());
    }
}
