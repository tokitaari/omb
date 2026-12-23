package io.github.tokitaari.omb.ui.branding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import io.github.tokitaari.omb.ui.branding.BrandingProperties.Colors;
import io.github.tokitaari.omb.ui.branding.BrandingProperties.Environment;
import io.github.tokitaari.omb.ui.branding.BrandingProperties.Font;
import io.github.tokitaari.omb.ui.branding.BrandingProperties.Footer;
import io.github.tokitaari.omb.ui.branding.BrandingProperties.Link;
import io.github.tokitaari.omb.ui.branding.BrandingProperties.Login;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Customer branding: defaults, validation of colors, texts, links and files, the generated theme
 * style sheet and the contrast warnings. See docs/testing/test-catalog.md (T-109 to T-114, T-119 to T-121, T-331).
 */
class BrandingTest {

    private static final String SVG = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\"/>";

    @TempDir
    Path dir;

    private static BrandingProperties props() {
        return new BrandingProperties(null, null, null, null, null, null, null, null, null, null, null, null, null, null);
    }

    private static Branding load(BrandingProperties properties) {
        return Branding.load(properties, "1.2.3");
    }

    // T-109 Without settings the UI looks like before
    @Test
    void withoutSettingsTheUiKeepsItsNameAndColorsAndOnlyTheFooterShowsTheVersion() {
        Branding branding = load(props());

        assertThat(branding.title()).isEqualTo("Open Message Bridge");
        assertThat(branding.logoUrl()).isNull();
        assertThat(branding.faviconUrl()).isEqualTo("/favicon.svg");
        assertThat(branding.customCssUrl()).isNull();
        assertThat(branding.mode()).isEqualTo("auto");
        assertThat(branding.environmentLabel()).isNull();
        assertThat(branding.footerText()).isNull();
        assertThat(branding.footerLinks()).isEmpty();
        assertThat(branding.version()).isEqualTo("1.2.3");
        assertThat(branding.poweredBy()).isFalse();
        assertThat(branding.welcomeText()).isNull();
        assertThat(branding.pageTitle("Overview")).isEqualTo("Overview · Open Message Bridge");
        assertThat(branding.themeCss()).doesNotContain("--primary:", "@font-face");
        assertThat(branding.themeCssUrl()).startsWith("/branding/theme.css?v=");
        assertThat(branding.warnings()).isEmpty();
    }

    // T-110 Colors become CSS variables with readable text colors; dark mode follows the system
    @Test
    void colorsBecomeCssVariablesWithAReadableTextColorAndDarkOverrides() {
        BrandingProperties properties = new BrandingProperties("ACME Message Hub", null, null, null, null, null,
                new Colors("#C8102E", "#1a1a1a", null, "#f7f7f7"), new Colors("#ff6b81", null, null, null),
                "auto", null, null, null, null, null);

        Branding branding = load(properties);
        String css = branding.themeCss();

        assertThat(css).contains("--primary:#c8102e;", "--on-primary:#ffffff;", "--nav-bg:#1a1a1a;",
                "--nav-fg:#ffffff;", "--bg:#f7f7f7;");
        // The dark block only overrides what colors-dark names, for the system setting and for mode "dark".
        assertThat(css).contains("@media (prefers-color-scheme: dark)", ":root:not([data-theme=light])",
                ":root[data-theme=dark]", "--primary:#ff6b81;", "--on-primary:#000000;");
        // The brand's navigation bar stays the same in dark mode; the page background does not carry over.
        String darkBlock = css.substring(css.indexOf("@media"));
        assertThat(darkBlock).contains("--nav-bg:#1a1a1a;", "--nav-fg:#ffffff;").doesNotContain("--bg:#f7f7f7");
        // Without colors-dark the light primary color carries over too.
        String onlyLight = load(new BrandingProperties(null, null, null, null, null, null,
                new Colors("#c8102e", null, null, null), null, null, null, null, null, null, null)).themeCss();
        assertThat(onlyLight.substring(onlyLight.indexOf("@media"))).contains("--primary:#c8102e;");
        assertThat(branding.title()).isEqualTo("ACME Message Hub");
        assertThat(branding.pageTitle("Log in")).isEqualTo("Log in · ACME Message Hub");
        assertThat(branding.warnings()).isEmpty();

        // A light primary color gets dark text on buttons.
        assertThat(load(new BrandingProperties(null, null, null, null, null, null,
                new Colors("#ffd200", null, null, null), null, null, null, null, null, null, null)).themeCss())
                .contains("--on-primary:#000000;");
        // Mode "light" and "dark" fix the scheme; anything else is refused.
        assertThat(load(new BrandingProperties(null, null, null, null, null, null, null, null, "DARK", null, null,
                null, null, null)).mode()).isEqualTo("dark");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, null, null, null, null, null, null, "night",
                null, null, null, null, null)))
                .hasMessageContaining("omb.branding.mode").hasMessageContaining("auto, light or dark");
    }

    // T-111 Invalid colors, texts and links stop the start with a clear message
    @Test
    void invalidColorsTextsAndLinksAreRefused() {
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, null, null, null, null,
                new Colors("red; } body { display:none", null, null, null), null, null, null, null, null, null, null)))
                .hasMessageContaining("omb.branding.colors.primary").hasMessageContaining("#rrggbb");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, null, null, null, null, null,
                new Colors(null, "blue", null, null), null, null, null, null, null, null)))
                .hasMessageContaining("omb.branding.colors-dark.nav-background");
        assertThatThrownBy(() -> load(new BrandingProperties("x".repeat(81), null, null, null, null, null, null, null,
                null, null, null, null, null, null)))
                .hasMessageContaining("omb.branding.title").hasMessageContaining("80");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, null, null, null, null, null, null, null,
                new Font("Inter\"; } * { x", null, null), null, null, null, null)))
                .hasMessageContaining("omb.branding.font.family");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, null, null, null, null, null, null, null,
                null, new Footer(null, List.of(new Link("Help", "javascript:alert(1)")), null, null, null, null, null, null), null, null, null)))
                .hasMessageContaining("omb.branding.footer.links[0].url").hasMessageContaining("https");
        List<Link> four = List.of(new Link("a", "https://a.example"), new Link("b", "https://b.example"),
                new Link("c", "https://c.example"), new Link("d", "https://d.example"));
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, null, null, null, null, null, null, null,
                null, new Footer(null, four, null, null, null, null, null, null), null, null, null)))
                .hasMessageContaining("omb.branding.footer.links").hasMessageContaining("at most 3");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, null, null, null, null, null, null, null,
                null, null, null, new Environment("PRODUCTION-CLUSTER-EU-WEST", null, null), null)))
                .hasMessageContaining("omb.branding.environment.label");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, null, null, null, null, null, null, null,
                null, null, null, new Environment("PROD", "#zzz", null), null)))
                .hasMessageContaining("omb.branding.environment.color");
    }

    // T-112 Footer, login text, environment badge and "powered by"
    @Test
    void footerLoginTextEnvironmentBadgeAndPoweredBy() {
        Branding branding = load(new BrandingProperties(null, null, null, null, null, null, null, null, null, null,
                new Footer("ACME Corp · IT Operations",
                        List.of(new Link("Support", "https://support.acme.example"),
                                new Link("Mail", "mailto:it@acme.example")), false, true, null, null, null, null),
                new Login("Only for ACME operators.\nCall 1234 for access."),
                new Environment("PROD", "#B3261E", null), null));

        assertThat(branding.footerText()).isEqualTo("ACME Corp · IT Operations");
        assertThat(branding.footerLinks()).extracting(Link::label).containsExactly("Support", "Mail");
        assertThat(branding.version()).isNull();
        assertThat(branding.poweredBy()).isTrue();
        assertThat(branding.welcomeText()).isEqualTo("Only for ACME operators.\nCall 1234 for access.");
        assertThat(branding.environmentLabel()).isEqualTo("PROD");
        assertThat(branding.pageTitle("Overview")).isEqualTo("[PROD] Overview · Open Message Bridge");
        assertThat(branding.themeCss()).contains("--env-bg:#b3261e;", "--env-fg:#ffffff;");
        // Without a color the badge is neutral gray.
        assertThat(load(new BrandingProperties(null, null, null, null, null, null, null, null, null, null, null,
                null, new Environment("TEST", null, null), null)).themeCss()).contains("--env-bg:#5b6575;");
    }

    // T-113 The bridge reads logo, favicon, font and custom CSS one time from the assets folder
    @Test
    void filesAreReadFromTheAssetsFolderAndServedUnderVersionedUrls() throws IOException {
        Files.writeString(dir.resolve("logo.svg"), SVG);
        Files.write(dir.resolve("favicon.png"), new byte[] {(byte) 0x89, 'P', 'N', 'G'});
        Files.writeString(dir.resolve("custom.css"), ".nav { border-bottom: 3px solid gold; }");
        Files.write(dir.resolve("inter-regular.woff2"), new byte[] {'w', 'O', 'F', '2'});
        Files.write(dir.resolve("inter-bold.woff2"), new byte[] {'w', 'O', 'F', '2', 'b'});

        Branding branding = load(new BrandingProperties("ACME", false, dir.toString(), "logo.svg", "favicon.png",
                "custom.css", null, null, null, new Font("Inter", "inter-regular.woff2", "inter-bold.woff2"), null,
                null, null, null));

        assertThat(branding.logoUrl()).matches("/branding/assets/logo\\.svg\\?v=[0-9a-f]{12}");
        assertThat(branding.faviconUrl()).matches("/branding/assets/favicon\\.png\\?v=[0-9a-f]{12}");
        assertThat(branding.customCssUrl()).matches("/branding/assets/custom\\.css\\?v=[0-9a-f]{12}");
        assertThat(branding.showTitleWithLogo()).isFalse();
        assertThat(branding.asset("logo.svg")).hasValueSatisfying(asset -> {
            assertThat(asset.contentType()).isEqualTo("image/svg+xml");
            assertThat(new String(asset.content(), StandardCharsets.UTF_8)).isEqualTo(SVG);
        });
        assertThat(branding.asset("favicon.png")).get().extracting(Branding.Asset::contentType)
                .isEqualTo("image/png");
        assertThat(branding.asset("inter-bold.woff2")).get().extracting(Branding.Asset::contentType)
                .isEqualTo("font/woff2");
        assertThat(branding.asset("custom.css")).get().extracting(Branding.Asset::contentType)
                .isEqualTo("text/css;charset=UTF-8");
        // Only the configured files are served, nothing else from the folder.
        Files.writeString(dir.resolve("secret.txt"), "x");
        assertThat(branding.asset("secret.txt")).isEmpty();
        assertThat(branding.asset("../logo.svg")).isEmpty();

        assertThat(branding.themeCss()).contains("@font-face", "font-family:\"Inter\"", "font-weight:400",
                "font-weight:700", "/branding/assets/inter-regular.woff2?v=", "format(\"woff2\")",
                "--font:\"Inter\", system-ui");
        // Changed content gives a new URL, so browsers do not keep an old logo after a restart.
        Files.writeString(dir.resolve("logo.svg"), SVG.replace("10", "20"));
        Branding changed = load(new BrandingProperties("ACME", false, dir.toString(), "logo.svg", null, null, null,
                null, null, null, null, null, null, null));
        assertThat(changed.logoUrl()).isNotEqualTo(branding.logoUrl());
    }

    // T-114 Missing, oversized, misplaced or wrongly typed files stop the start; poor contrast is reported
    @Test
    void badFilesAreRefusedAndPoorContrastIsReported() throws IOException {
        Files.writeString(dir.resolve("logo.svg"), SVG);
        Files.writeString(dir.resolve("logo.txt"), "x");
        Files.write(dir.resolve("huge.png"), new byte[600 * 1024]);

        assertThatThrownBy(() -> load(new BrandingProperties(null, null, null, "logo.svg", null, null, null, null,
                null, null, null, null, null, null)))
                .hasMessageContaining("omb.branding.assets-dir");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, dir.resolve("nope").toString(), "logo.svg",
                null, null, null, null, null, null, null, null, null, null)))
                .hasMessageContaining("omb.branding.assets-dir").hasMessageContaining("not a readable folder");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, dir.toString(), "missing.svg", null, null,
                null, null, null, null, null, null, null, null)))
                .hasMessageContaining("omb.branding.logo").hasMessageContaining("missing.svg");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, dir.toString(), "../logo.svg", null, null,
                null, null, null, null, null, null, null, null)))
                .hasMessageContaining("omb.branding.logo").hasMessageContaining("file name");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, dir.toString(), "logo.txt", null, null,
                null, null, null, null, null, null, null, null)))
                .hasMessageContaining("omb.branding.logo").hasMessageContaining(".svg, .png");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, dir.toString(), null, null, "logo.svg",
                null, null, null, null, null, null, null, null)))
                .hasMessageContaining("omb.branding.custom-css").hasMessageContaining(".css");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, dir.toString(), "huge.png", null, null,
                null, null, null, null, null, null, null, null)))
                .hasMessageContaining("omb.branding.logo").hasMessageContaining("512 KB");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, dir.toString(), null, null, null, null, null,
                null, new Font("Inter", "logo.svg", null), null, null, null, null)))
                .hasMessageContaining("omb.branding.font.regular").hasMessageContaining(".woff2");

        // Gray text on a gray nav bar and a dark page background are allowed but reported.
        Branding poor = load(new BrandingProperties(null, null, null, null, null, null,
                new Colors(null, "#777777", "#999999", "#333333"), null, null, null, null, null, null, null));
        assertThat(poor.warnings()).anySatisfy(warning -> assertThat(warning)
                .contains("colors.nav-text", "colors.nav-background", "4.5"));
        assertThat(poor.warnings()).anySatisfy(warning -> assertThat(warning).contains("colors.background"));
        // The bridge reports colors that dark mode takes from the light colors one time, under the setting that has them.
        assertThat(poor.warnings()).noneMatch(warning -> warning.contains("colors-dark"));
    }

    // T-119 An optional logo in the footer, with alt text and link
    @Test
    void theFooterCanShowALogoWithAltTextAndLink() throws IOException {
        Files.writeString(dir.resolve("group.svg"), SVG);

        Branding branding = load(new BrandingProperties(null, null, dir.toString(), null, null, null, null, null,
                null, null, new Footer("ACME Corp · IT Operations", null, null, null, "group.svg",
                        "Member of the Example Group", "https://group.example", null), null, null, null));

        assertThat(branding.footerLogoUrl()).matches("/branding/assets/group\\.svg\\?v=[0-9a-f]{12}");
        assertThat(branding.footerLogoAlt()).isEqualTo("Member of the Example Group");
        assertThat(branding.footerLogoLink()).isEqualTo("https://group.example");
        assertThat(branding.asset("group.svg")).isPresent();
        // Without a logo there is nothing to show.
        assertThat(load(props()).footerLogoUrl()).isNull();

        // The logo needs the assets folder, an image type and an alt text; the link follows the link rules.
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, null, null, null, null, null, null, null,
                null, new Footer(null, null, null, null, "group.svg", "Group", null, null), null, null, null)))
                .hasMessageContaining("omb.branding.assets-dir");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, dir.toString(), null, null, null, null,
                null, null, null, new Footer(null, null, null, null, "group.svg", null, null, null), null, null, null)))
                .hasMessageContaining("omb.branding.footer.logo-alt").hasMessageContaining("required");
        Files.writeString(dir.resolve("group.css"), "x");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, dir.toString(), null, null, null, null,
                null, null, null, new Footer(null, null, null, null, "group.css", "Group", null, null), null, null, null)))
                .hasMessageContaining("omb.branding.footer.logo").hasMessageContaining(".svg, .png");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, dir.toString(), null, null, null, null,
                null, null, null, new Footer(null, null, null, null, "group.svg", "Group", "ftp://group.example", null),
                null, null, null)))
                .hasMessageContaining("omb.branding.footer.logo-url").hasMessageContaining("https");
    }

    // T-120 Optional dark-mode logos for the navigation bar and the footer
    @Test
    void darkModeLogosAreUsedInDarkModeAndFallBackToTheLightLogos() throws IOException {
        Files.writeString(dir.resolve("logo.svg"), SVG);
        Files.writeString(dir.resolve("logo-dark.svg"), SVG.replace("10", "11"));
        Files.writeString(dir.resolve("group.svg"), SVG.replace("10", "12"));
        Files.writeString(dir.resolve("group-dark.png"), "png");

        Branding auto = load(darkLogos("auto", "logo-dark.svg", "group-dark.png"));
        String light = "/branding/assets/logo\\.svg\\?v=[0-9a-f]{12}";
        String dark = "/branding/assets/logo-dark\\.svg\\?v=[0-9a-f]{12}";
        String footerLight = "/branding/assets/group\\.svg\\?v=[0-9a-f]{12}";
        String footerDark = "/branding/assets/group-dark\\.png\\?v=[0-9a-f]{12}";
        // Mode auto: the light logo is the image, the dark one a source for the system's dark setting.
        assertThat(auto.logoUrl()).matches(light);
        assertThat(auto.logoDarkUrl()).matches(dark);
        assertThat(auto.logoSrc()).matches(light);
        assertThat(auto.logoDarkSource()).matches(dark);
        assertThat(auto.footerLogoSrc()).matches(footerLight);
        assertThat(auto.footerLogoDarkSource()).matches(footerDark);
        assertThat(auto.asset("logo-dark.svg")).isPresent();
        assertThat(auto.asset("group-dark.png")).get().extracting(Branding.Asset::contentType)
                .isEqualTo("image/png");

        // Mode dark: the dark logos are the images; mode light: the dark logos are never shown.
        Branding fixedDark = load(darkLogos("dark", "logo-dark.svg", "group-dark.png"));
        assertThat(fixedDark.logoSrc()).matches(dark);
        assertThat(fixedDark.logoDarkSource()).isNull();
        assertThat(fixedDark.footerLogoSrc()).matches(footerDark);
        assertThat(fixedDark.footerLogoDarkSource()).isNull();
        Branding fixedLight = load(darkLogos("light", "logo-dark.svg", "group-dark.png"));
        assertThat(fixedLight.logoSrc()).matches(light);
        assertThat(fixedLight.logoDarkSource()).isNull();
        assertThat(fixedLight.footerLogoSrc()).matches(footerLight);
        assertThat(fixedLight.footerLogoDarkSource()).isNull();

        // Without dark logos the light logos are shown in every mode.
        for (String mode : List.of("auto", "dark", "light")) {
            Branding fallback = load(darkLogos(mode, null, null));
            assertThat(fallback.logoDarkUrl()).isNull();
            assertThat(fallback.logoSrc()).matches(light);
            assertThat(fallback.logoDarkSource()).isNull();
            assertThat(fallback.footerLogoSrc()).matches(footerLight);
            assertThat(fallback.footerLogoDarkSource()).isNull();
        }
        // Without any logo there is nothing to show.
        assertThat(load(props()).logoSrc()).isNull();
        assertThat(load(props()).footerLogoSrc()).isNull();

        // A dark logo needs its light logo, the assets folder and an image type.
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, dir.toString(), null, null, null, null, null,
                null, null, null, null, null, "logo-dark.svg")))
                .hasMessageContaining("omb.branding.logo-dark").hasMessageContaining("omb.branding.logo");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, dir.toString(), null, null, null, null, null,
                null, null, new Footer(null, null, null, null, null, null, null, "group-dark.png"), null, null, null)))
                .hasMessageContaining("omb.branding.footer.logo-dark").hasMessageContaining("omb.branding.footer.logo");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, null, null, null, null, null, null,
                null, null, null, null, null, "logo-dark.svg")))
                .hasMessageContaining("omb.branding.assets-dir");
        Files.writeString(dir.resolve("logo-dark.css"), "x");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, dir.toString(), "logo.svg", null, null, null,
                null, null, null, null, null, null, "logo-dark.css")))
                .hasMessageContaining("omb.branding.logo-dark").hasMessageContaining(".svg, .png");
        assertThatThrownBy(() -> load(new BrandingProperties(null, null, dir.toString(), null, null, null, null, null,
                null, null, new Footer(null, null, null, null, "group.svg", "Group", null, "missing.svg"), null, null,
                null)))
                .hasMessageContaining("omb.branding.footer.logo-dark").hasMessageContaining("not found");
    }

    private BrandingProperties darkLogos(String mode, String logoDark, String footerLogoDark) {
        return new BrandingProperties(null, null, dir.toString(), "logo.svg", null, null, null, null, mode, null,
                new Footer(null, null, null, null, "group.svg", "Member of the Example Group", null, footerLogoDark),
                null, null, logoDark);
    }

    // T-121 The environment badge can have its own color in dark mode
    @Test
    void theEnvironmentBadgeCanHaveItsOwnColorInDarkMode() {
        String css = load(new BrandingProperties(null, null, null, null, null, null, null, null, null, null, null,
                null, new Environment("PROD", "#b3261e", "#FFB4AB"), null)).themeCss();

        // The light color stays in :root, the dark color with a readable text color goes to the dark block.
        String root = css.substring(css.indexOf(":root{"), css.indexOf("@media"));
        String darkBlock = css.substring(css.indexOf("@media"));
        assertThat(root).contains("--env-bg:#b3261e;", "--env-fg:#ffffff;");
        assertThat(darkBlock).contains("--env-bg:#ffb4ab;", "--env-fg:#000000;").doesNotContain("#b3261e");
        assertThat(css).contains(":root[data-theme=dark]{--env-bg:#ffb4ab;");

        // Without color-dark the light badge color is used in dark mode too.
        assertThat(load(new BrandingProperties(null, null, null, null, null, null, null, null, null, null, null,
                null, new Environment("PROD", "#b3261e", null), null)).themeCss()).doesNotContain("@media");
        // color-dark alone keeps the gray badge in light mode.
        String onlyDark = load(new BrandingProperties(null, null, null, null, null, null, null, null, null, null,
                null, null, new Environment("TEST", null, "#ffb4ab"), null)).themeCss();
        assertThat(onlyDark.substring(0, onlyDark.indexOf("@media"))).contains("--env-bg:#5b6575;");
        assertThat(onlyDark.substring(onlyDark.indexOf("@media"))).contains("--env-bg:#ffb4ab;");

        assertThatThrownBy(() -> load(new BrandingProperties(null, null, null, null, null, null, null, null, null,
                null, null, null, new Environment("PROD", null, "red"), null)))
                .hasMessageContaining("omb.branding.environment.color-dark").hasMessageContaining("#rrggbb");
    }

    @Test
    void contrastRatioMatchesWcag() {
        assertThat(Contrast.ratio("#000000", "#ffffff")).isEqualTo(21.0, org.assertj.core.data.Offset.offset(0.01));
        assertThat(Contrast.ratio("#777777", "#ffffff")).isEqualTo(4.48, org.assertj.core.data.Offset.offset(0.01));
        assertThat(Contrast.readableTextOn("#1f5fbf")).isEqualTo("#ffffff");
        assertThat(Contrast.readableTextOn("#ffd200")).isEqualTo("#000000");
    }

    // T-331 The examples for the custom style sheet use only names of the original style sheet
    @Test
    void customCssExamplesMatchTheOriginalStyleSheet() throws IOException {
        String original = Files.readString(Path.of("src/main/resources/static/css/omb.css"));
        String example = Files.readString(Path.of("dev/branding-example/custom.css"));
        // The rules without the text of the comments: each rule is on one line.
        List<String> rules = example.lines().filter(line -> line.matches("[.:@a-z].*}")).toList();
        assertThat(rules).hasSizeGreaterThan(7);
        List<String> names = Pattern.compile("(?<![\\w-])(\\.[a-z][a-z-]*|--[a-z][a-z0-9-]*)|\\[data-theme=[a-z]+]")
                .matcher(String.join("\n", rules)).results().map(MatchResult::group).distinct().toList();
        assertThat(names).contains(".nav", ".logo", "--line", "[data-theme=dark]");
        assertThat(names).allSatisfy(name ->
                assertThat(Pattern.compile(Pattern.quote(name) + "(?![\\w-])").matcher(original).find()).as(name).isTrue());
        // Each example is one comment that ends on its own line, so that a user can switch it on.
        assertThat(example.lines().filter("*/"::equals).count())
                .isEqualTo(example.lines().filter(line -> line.matches("/\\* [2-9]\\. .*[^/]")).count());
    }
}
