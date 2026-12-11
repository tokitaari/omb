package io.github.tokitaari.omb.ui.branding;

import java.util.List;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Customer branding of the web UI under {@code omb.branding}. Every setting is optional; without
 * any the UI looks as it always did. Files (logo, favicon, fonts, custom CSS) are read once at
 * start-up from {@code assets-dir}, so changes take effect after a restart. Validated by
 * {@link Branding#load}.
 *
 * @param title            product name in the navigation bar, browser tab titles and the login page
 * @param showTitleWithLogo show the title next to the logo; turn off when the logo already holds the name
 * @param assetsDir        folder with the files below, e.g. a mounted ConfigMap
 * @param logo             file name of the logo (.svg, .png, .jpg, .webp)
 * @param favicon          file name of the favicon (.svg, .png, .ico)
 * @param customCss        file name of an extra style sheet, loaded last
 * @param colors           base colors, {@code #rrggbb}
 * @param colorsDark       base colors in dark mode; unset primary and navigation colors keep the
 *                         light value, an unset background uses the built-in dark palette
 * @param mode             {@code auto} (follow the system setting), {@code light} or {@code dark}
 * @param font             font of the UI
 * @param footer           footer line
 * @param login            login page text
 * @param environment      badge in the navigation bar and tab titles, e.g. PROD
 * @param logoDark         optional file name of the logo for dark mode; requires {@code logo}, which
 *                         is shown in dark mode too when this is not set
 */
@ConfigurationProperties(prefix = "omb.branding")
public record BrandingProperties(String title, Boolean showTitleWithLogo, String assetsDir, String logo,
        String favicon, String customCss, Colors colors, Colors colorsDark, String mode, Font font, Footer footer,
        Login login, Environment environment, String logoDark) {

    /**
     * @param primary       buttons and highlights
     * @param navBackground navigation bar
     * @param navText       navigation bar text; default: black or white, whichever reads better
     * @param background    page background
     */
    public record Colors(String primary, String navBackground, String navText, String background) {
    }

    /**
     * @param family  CSS font family name, e.g. {@code Inter}; the system font is the fallback
     * @param regular file name of the regular weight (.woff2 or .woff) in the assets folder
     * @param bold    file name of the bold weight
     */
    public record Font(String family, String regular, String bold) {
    }

    /**
     * @param text        one line of text, e.g. company and team
     * @param links       up to 3 links (https, http or mailto)
     * @param showVersion show the bridge version; default true
     * @param poweredBy   add "Powered by Open Message Bridge"; default false
     * @param logo        file name of a small logo after the text (.svg, .png, .jpg, .webp), e.g. of a parent group
     * @param logoAlt     text for screen readers and the tooltip, e.g. "Member of the Example Group";
     *                    required with a logo
     * @param logoUrl     optional link of the logo (https, http or mailto)
     * @param logoDark    optional file name of the footer logo for dark mode; requires {@code logo},
     *                    which is shown in dark mode too when this is not set
     */
    public record Footer(String text, List<Link> links, Boolean showVersion, Boolean poweredBy, String logo,
            String logoAlt, String logoUrl, String logoDark) {
    }

    public record Link(String label, String url) {
    }

    /** @param welcomeText text under the title on the login page; line breaks are kept */
    public record Login(String welcomeText) {
    }

    /**
     * @param label short name of the environment, e.g. PROD or TEST
     * @param color     badge color, {@code #rrggbb}; default gray
     * @param colorDark optional badge color in dark mode, {@code #rrggbb}; default {@code color}
     */
    public record Environment(String label, String color, String colorDark) {
    }
}
