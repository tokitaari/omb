package io.github.tokitaari.omb.ui.branding;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

import io.github.tokitaari.omb.ui.branding.BrandingProperties.Colors;
import io.github.tokitaari.omb.ui.branding.BrandingProperties.Link;

/**
 * The validated branding that the templates use: texts, URLs of the files, the generated theme
 * style sheet, and the files. The class reads the files into memory one time. Incorrect settings
 * cause an {@link IllegalArgumentException} that names the property. Thus the bridge does not start
 * with a half-applied branding.
 */
public final class Branding {

    static final String DEFAULT_TITLE = "Open Message Bridge";
    static final String DEFAULT_FAVICON = "/favicon.svg";
    static final String ASSET_PATH = "/branding/assets/";
    static final String THEME_PATH = "/branding/theme.css";

    /** Colors of the built-in theme, for contrast checks against configured colors. */
    private static final String LIGHT_TEXT = "#1d2430";
    private static final String DARK_TEXT = "#e3e8ef";
    private static final String DEFAULT_NAV_BACKGROUND = "#1d2430";
    private static final String DEFAULT_ENVIRONMENT_COLOR = "#5b6575";
    private static final String FONT_FALLBACK = "system-ui, -apple-system, \"Segoe UI\", Roboto, sans-serif";

    private static final Pattern HEX = Pattern.compile("#[0-9a-fA-F]{6}");
    private static final Pattern FILE_NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9._-]{0,99}");
    private static final Pattern FONT_FAMILY = Pattern.compile("[A-Za-z0-9 _-]{1,64}");
    private static final Pattern ENVIRONMENT = Pattern.compile("[A-Za-z0-9 ._-]{1,16}");
    private static final Pattern URL = Pattern.compile("(https?://|mailto:)[^\\s\"'<>]+", Pattern.CASE_INSENSITIVE);

    private static final List<String> IMAGES = List.of(".svg", ".png", ".jpg", ".jpeg", ".webp");
    private static final List<String> ICONS = List.of(".svg", ".png", ".ico");
    private static final List<String> FONTS = List.of(".woff2", ".woff");
    private static final List<String> STYLES = List.of(".css");
    private static final Map<String, String> CONTENT_TYPES = Map.of(".svg", "image/svg+xml", ".png", "image/png",
            ".jpg", "image/jpeg", ".jpeg", "image/jpeg", ".webp", "image/webp", ".ico", "image/x-icon",
            ".woff2", "font/woff2", ".woff", "font/woff", ".css", "text/css;charset=UTF-8");

    /** A file from the assets folder. */
    public record Asset(String name, byte[] content, String contentType, String hash) {
    }

    private final String title;
    private final boolean showTitleWithLogo;
    private final String logoUrl;
    private final String logoDarkUrl;
    private final String faviconUrl;
    private final String customCssUrl;
    private final String mode;
    private final String footerText;
    private final List<Link> footerLinks;
    private final String footerLogoUrl;
    private final String footerLogoDarkUrl;
    private final String footerLogoAlt;
    private final String footerLogoLink;
    private final String version;
    private final boolean poweredBy;
    private final String welcomeText;
    private final String environmentLabel;
    private final String themeCss;
    private final String themeCssUrl;
    private final Map<String, Asset> assets;
    private final List<String> warnings;

    private Branding(Builder b) {
        title = b.title;
        showTitleWithLogo = b.showTitleWithLogo;
        logoUrl = b.logoUrl;
        logoDarkUrl = b.logoDarkUrl;
        faviconUrl = b.faviconUrl;
        customCssUrl = b.customCssUrl;
        mode = b.mode;
        footerText = b.footerText;
        footerLinks = List.copyOf(b.footerLinks);
        footerLogoUrl = b.footerLogoUrl;
        footerLogoDarkUrl = b.footerLogoDarkUrl;
        footerLogoAlt = b.footerLogoAlt;
        footerLogoLink = b.footerLogoLink;
        version = b.version;
        poweredBy = b.poweredBy;
        welcomeText = b.welcomeText;
        environmentLabel = b.environmentLabel;
        themeCss = b.themeCss;
        themeCssUrl = THEME_PATH + "?v=" + hash(themeCss.getBytes(StandardCharsets.UTF_8));
        assets = Map.copyOf(b.assets);
        warnings = List.copyOf(b.warnings);
    }

    /**
     * Validates the settings and reads the files.
     *
     * @param version the bridge version shown in the footer, or null if unknown
     */
    public static Branding load(BrandingProperties properties, String version) {
        Builder b = new Builder();
        b.title = text(properties.title(), "omb.branding.title", 80);
        if (b.title == null) {
            b.title = DEFAULT_TITLE;
        }
        b.showTitleWithLogo = properties.showTitleWithLogo() == null || properties.showTitleWithLogo();
        b.mode = mode(properties.mode());
        b.assetsDir = assetsDir(properties);

        String logo = b.asset("logo", properties.logo(), IMAGES, 512);
        b.logoUrl = logo == null ? null : b.url(logo);
        b.logoDarkUrl = b.darkLogo("logo", logo, properties.logoDark());
        String favicon = b.asset("favicon", properties.favicon(), ICONS, 512);
        b.faviconUrl = favicon == null ? DEFAULT_FAVICON : b.url(favicon);
        String customCss = b.asset("custom-css", properties.customCss(), STYLES, 256);
        b.customCssUrl = customCss == null ? null : b.url(customCss);

        BrandingProperties.Footer footer = properties.footer();
        if (footer != null) {
            b.footerText = text(footer.text(), "omb.branding.footer.text", 200);
            b.footerLinks = links(footer.links());
            b.poweredBy = Boolean.TRUE.equals(footer.poweredBy());
            String footerLogo = b.asset("footer.logo", footer.logo(), IMAGES, 512);
            b.footerLogoDarkUrl = b.darkLogo("footer.logo", footerLogo, footer.logoDark());
            if (footerLogo != null) {
                b.footerLogoUrl = b.url(footerLogo);
                b.footerLogoAlt = text(footer.logoAlt(), "omb.branding.footer.logo-alt", 100);
                if (b.footerLogoAlt == null) {
                    throw new IllegalArgumentException("omb.branding.footer.logo-alt is required with "
                            + "omb.branding.footer.logo, for example \"Member of the Example Group\"");
                }
                if (!blank(footer.logoUrl())) {
                    b.footerLogoLink = url(footer.logoUrl(), "omb.branding.footer.logo-url");
                }
            }
        }
        boolean showVersion = footer == null || footer.showVersion() == null || footer.showVersion();
        b.version = showVersion ? version : null;
        if (properties.login() != null) {
            b.welcomeText = text(properties.login().welcomeText(), "omb.branding.login.welcome-text", 1000);
        }

        StringBuilder css = new StringBuilder("/* Generated from omb.branding. */\n");
        StringBuilder root = new StringBuilder();
        colors(b, properties.colors(), properties.colors(), "omb.branding.colors", LIGHT_TEXT, null, root);
        environment(b, properties.environment(), root);
        String environmentDark = environmentDark(properties.environment());
        font(b, properties.font(), css, root);
        if (!root.isEmpty()) {
            css.append(":root{").append(root).append("}\n");
        }
        StringBuilder dark = new StringBuilder();
        colors(b, darkColors(properties.colors(), properties.colorsDark()), properties.colorsDark(),
                "omb.branding.colors-dark", DARK_TEXT, properties.colors(), dark);
        dark.append(environmentDark);
        if (!dark.isEmpty()) {
            css.append("@media (prefers-color-scheme: dark){:root:not([data-theme=light]){").append(dark)
                    .append("}}\n");
            css.append(":root[data-theme=dark]{").append(dark).append("}\n");
        }
        b.themeCss = css.toString();
        return new Branding(b);
    }

    private static String mode(String value) {
        if (value == null || value.isBlank()) {
            return "auto";
        }
        String mode = value.trim().toLowerCase(Locale.ROOT);
        if (!List.of("auto", "light", "dark").contains(mode)) {
            throw new IllegalArgumentException("omb.branding.mode must be auto, light or dark, not '" + value + "'");
        }
        return mode;
    }

    private static Path assetsDir(BrandingProperties p) {
        boolean needsFiles = p.logo() != null || p.logoDark() != null || p.favicon() != null
                || p.customCss() != null
                || (p.footer() != null && (p.footer().logo() != null || p.footer().logoDark() != null))
                || (p.font() != null && (p.font().regular() != null || p.font().bold() != null));
        if (p.assetsDir() == null || p.assetsDir().isBlank()) {
            if (needsFiles) {
                throw new IllegalArgumentException(
                        "omb.branding.assets-dir is required for logo, favicon, custom-css and font files");
            }
            return null;
        }
        Path dir = Path.of(p.assetsDir());
        if (!Files.isDirectory(dir) || !Files.isReadable(dir)) {
            throw new IllegalArgumentException("omb.branding.assets-dir " + dir + " is not a readable folder");
        }
        return dir;
    }

    /**
     * Writes the color variables of one scheme. The contrast check is only for pairs with a color
     * set under {@code key}. Thus the check reports values from the light colors only one time.
     */
    private static void colors(Builder b, Colors colors, Colors own, String key, String defaultText, Colors light,
            StringBuilder out) {
        if (colors == null) {
            return;
        }
        String primary = hex(colors.primary(), key + ".primary");
        String navBackground = hex(colors.navBackground(), key + ".nav-background");
        String navText = hex(colors.navText(), key + ".nav-text");
        String background = hex(colors.background(), key + ".background");
        if (primary != null) {
            String onPrimary = Contrast.readableTextOn(primary);
            out.append("--primary:").append(primary).append(";--on-primary:").append(onPrimary).append(';');
            if (own != null && !blank(own.primary())) {
                b.checkContrast(onPrimary, "button text", primary, key + ".primary");
            }
        }
        if (navBackground != null) {
            out.append("--nav-bg:").append(navBackground).append(';');
        }
        if (navText == null && navBackground != null) {
            navText = Contrast.readableTextOn(navBackground);
        }
        if (navText != null) {
            out.append("--nav-fg:").append(navText).append(';');
            String against = navBackground != null ? navBackground
                    : light != null && light.navBackground() != null ? light.navBackground().toLowerCase(Locale.ROOT)
                    : DEFAULT_NAV_BACKGROUND;
            if (own != null && (!blank(own.navText()) || !blank(own.navBackground()))) {
                b.checkContrast(navText, key + ".nav-text", against,
                        navBackground != null ? key + ".nav-background" : "the navigation bar");
            }
        }
        if (background != null) {
            out.append("--bg:").append(background).append(';');
            b.checkContrast(defaultText, "page text", background, key + ".background");
        }
    }

    /**
     * Colors for dark mode. The primary and navigation colors of the brand come from the light colors,
     * if colors-dark does not name its own. The page background always uses the dark palette, if
     * colors-dark does not set one.
     */
    private static Colors darkColors(Colors light, Colors dark) {
        if (light == null) {
            return dark;
        }
        Colors d = dark == null ? new Colors(null, null, null, null) : dark;
        boolean ownNav = d.navBackground() != null && !d.navBackground().isBlank();
        return new Colors(blank(d.primary()) ? light.primary() : d.primary(),
                ownNav ? d.navBackground() : light.navBackground(),
                // A dark-mode nav color without its own text color gets a computed one.
                !blank(d.navText()) ? d.navText() : ownNav ? null : light.navText(),
                d.background());
    }

    private static boolean blank(String value) {
        return value == null || value.isBlank();
    }

    private static void environment(Builder b, BrandingProperties.Environment environment, StringBuilder root) {
        if (environment == null || environment.label() == null || environment.label().isBlank()) {
            return;
        }
        String label = environment.label().trim();
        if (!ENVIRONMENT.matcher(label).matches()) {
            throw new IllegalArgumentException("omb.branding.environment.label must be 1 to 16 letters, digits, "
                    + "spaces, dots, dashes or underscores, not '" + environment.label() + "'");
        }
        String color = hex(environment.color(), "omb.branding.environment.color");
        if (color == null) {
            color = DEFAULT_ENVIRONMENT_COLOR;
        }
        b.environmentLabel = label;
        root.append("--env-bg:").append(color).append(";--env-fg:").append(Contrast.readableTextOn(color))
                .append(';');
    }

    /** Badge variables for dark mode; empty without {@code color-dark}, so the light color carries over. */
    private static String environmentDark(BrandingProperties.Environment environment) {
        if (environment == null || blank(environment.label())) {
            return "";
        }
        String color = hex(environment.colorDark(), "omb.branding.environment.color-dark");
        return color == null ? ""
                : "--env-bg:" + color + ";--env-fg:" + Contrast.readableTextOn(color) + ";";
    }

    private static void font(Builder b, BrandingProperties.Font font, StringBuilder css, StringBuilder root) {
        if (font == null) {
            return;
        }
        if (font.family() == null || font.family().isBlank()) {
            if (font.regular() != null || font.bold() != null) {
                throw new IllegalArgumentException("omb.branding.font.family is required for font files");
            }
            return;
        }
        String family = font.family().trim();
        if (!FONT_FAMILY.matcher(family).matches()) {
            throw new IllegalArgumentException("omb.branding.font.family can hold only letters, digits, spaces, "
                    + "dashes and underscores, at most 64, not '" + font.family() + "'");
        }
        fontFace(b, family, b.asset("font.regular", font.regular(), FONTS, 1024), 400, css);
        fontFace(b, family, b.asset("font.bold", font.bold(), FONTS, 1024), 700, css);
        root.append("--font:\"").append(family).append("\", ").append(FONT_FALLBACK).append(';');
    }

    private static void fontFace(Builder b, String family, String file, int weight, StringBuilder css) {
        if (file == null) {
            return;
        }
        String format = file.endsWith(".woff2") ? "woff2" : "woff";
        css.append("@font-face{font-family:\"").append(family).append("\";src:url(\"").append(b.url(file))
                .append("\") format(\"").append(format).append("\");font-weight:").append(weight)
                .append(";font-style:normal;font-display:swap;}\n");
    }

    private static List<Link> links(List<Link> links) {
        if (links == null) {
            return List.of();
        }
        if (links.size() > 3) {
            throw new IllegalArgumentException("omb.branding.footer.links can hold at most 3 links, not "
                    + links.size());
        }
        List<Link> result = new ArrayList<>();
        for (int i = 0; i < links.size(); i++) {
            Link link = links.get(i);
            String key = "omb.branding.footer.links[" + i + "]";
            String label = text(link.label(), key + ".label", 40);
            if (label == null) {
                throw new IllegalArgumentException(key + ".label is required");
            }
            result.add(new Link(label, url(link.url(), key + ".url")));
        }
        return result;
    }

    private static String url(String value, String key) {
        String url = value == null ? "" : value.trim();
        if (url.length() > 500 || !URL.matcher(url).matches()) {
            throw new IllegalArgumentException(key + " must start with https://, http:// or mailto:, not '"
                    + value + "'");
        }
        return url;
    }

    private static String text(String value, String key, int max) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String text = value.strip();
        if (text.length() > max) {
            throw new IllegalArgumentException(key + " can have at most " + max + " characters, not "
                    + text.length());
        }
        return text;
    }

    private static String hex(String value, String key) {
        if (value == null || value.isBlank()) {
            return null;
        }
        String color = value.trim();
        if (!HEX.matcher(color).matches()) {
            throw new IllegalArgumentException(key + " must be a color like #rrggbb, not '" + value + "'");
        }
        return color.toLowerCase(Locale.ROOT);
    }

    static String hash(byte[] content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content);
            return HexFormat.of().formatHex(digest, 0, 6);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The product name. */
    public String title() {
        return title;
    }

    /** Whether the title shows next to the logo. */
    public boolean showTitleWithLogo() {
        return showTitleWithLogo;
    }

    /** Path of the logo, without context path; null without a logo. */
    public String logoUrl() {
        return logoUrl;
    }

    /** Path of the dark-mode logo, without context path; null without one. */
    public String logoDarkUrl() {
        return logoDarkUrl;
    }

    /** The logo image to show: the dark logo in mode {@code dark} if set, else the logo; null without one. */
    public String logoSrc() {
        return src(logoUrl, logoDarkUrl);
    }

    /**
     * The dark logo as a {@code <picture>} source for the system's dark setting; only in mode
     * {@code auto}, because fixed modes already pick the image in {@link #logoSrc()}.
     */
    public String logoDarkSource() {
        return darkSource(logoDarkUrl);
    }

    /** The URL of the favicon. */
    public String faviconUrl() {
        return faviconUrl;
    }

    /** The content type of the favicon. */
    public String faviconType() {
        String name = faviconUrl.replaceAll("\\?.*", "");
        return CONTENT_TYPES.get(name.substring(name.lastIndexOf('.')));
    }

    /** The URL of the custom style sheet, or null. */
    public String customCssUrl() {
        return customCssUrl;
    }

    /** {@code auto}, {@code light} or {@code dark}. */
    public String mode() {
        return mode;
    }

    /** Value of the {@code data-theme} attribute; null for {@code auto}, which follows the system. */
    public String dataTheme() {
        return "auto".equals(mode) ? null : mode;
    }

    /** The text of the footer, or null. */
    public String footerText() {
        return footerText;
    }

    /** The links of the footer. */
    public List<Link> footerLinks() {
        return footerLinks;
    }

    /** Path of the footer logo, without context path; null without one. */
    public String footerLogoUrl() {
        return footerLogoUrl;
    }

    /** Path of the dark-mode footer logo, without context path; null without one. */
    public String footerLogoDarkUrl() {
        return footerLogoDarkUrl;
    }

    /** The footer logo image to show, chosen like {@link #logoSrc()}. */
    public String footerLogoSrc() {
        return src(footerLogoUrl, footerLogoDarkUrl);
    }

    /** The dark footer logo as a {@code <picture>} source, like {@link #logoDarkSource()}. */
    public String footerLogoDarkSource() {
        return darkSource(footerLogoDarkUrl);
    }

    private String src(String light, String dark) {
        return "dark".equals(mode) && dark != null ? dark : light;
    }

    private String darkSource(String dark) {
        return "auto".equals(mode) ? dark : null;
    }

    /** The alt text of the footer logo, or null. */
    public String footerLogoAlt() {
        return footerLogoAlt;
    }

    /** Link of the footer logo; null if the logo is not linked. */
    public String footerLogoLink() {
        return footerLogoLink;
    }

    /** The bridge version for the footer; null if hidden or unknown. */
    public String version() {
        return version;
    }

    /** Whether the footer shows "Powered by Open Message Bridge". */
    public boolean poweredBy() {
        return poweredBy;
    }

    /** The text of the login page, or null. */
    public String welcomeText() {
        return welcomeText;
    }

    /** The environment badge, for example PROD, or null. */
    public String environmentLabel() {
        return environmentLabel;
    }

    /** Browser tab title of a page, for example {@code [PROD] Overview · ACME Message Hub}. */
    public String pageTitle(String page) {
        return (environmentLabel == null ? "" : "[" + environmentLabel + "] ") + page + " · " + title;
    }

    /** The generated theme style sheet. */
    public String themeCss() {
        return themeCss;
    }

    /** Returns the URL of the theme style sheet, with a hash of its content against old caches. */
    public String themeCssUrl() {
        return themeCssUrl;
    }

    /** A configured file by name; other files in the assets folder are never served. */
    public Optional<Asset> asset(String name) {
        return Optional.ofNullable(assets.get(name));
    }

    /** Settings that work but are hard to read, such as low contrast. */
    public List<String> warnings() {
        return warnings;
    }

    private static final class Builder {
        String title;
        boolean showTitleWithLogo;
        String logoUrl;
        String logoDarkUrl;
        String faviconUrl;
        String customCssUrl;
        String mode;
        String footerText;
        List<Link> footerLinks = List.of();
        String footerLogoUrl;
        String footerLogoDarkUrl;
        String footerLogoAlt;
        String footerLogoLink;
        String version;
        boolean poweredBy;
        String welcomeText;
        String environmentLabel;
        String themeCss;
        Path assetsDir;
        final Map<String, Asset> assets = new LinkedHashMap<>();
        final java.util.Set<String> warnings = new java.util.LinkedHashSet<>();

        /** Reads a configured file and returns its name, or null if the setting is empty. */
        String asset(String setting, String name, List<String> extensions, int maxKb) {
            if (name == null || name.isBlank()) {
                return null;
            }
            String key = "omb.branding." + setting;
            String file = name.trim();
            if (!FILE_NAME.matcher(file).matches() || file.contains("..")) {
                throw new IllegalArgumentException(key + " must be a plain file name in omb.branding.assets-dir, "
                        + "not '" + name + "'");
            }
            String lower = file.toLowerCase(Locale.ROOT);
            String extension = extensions.stream().filter(lower::endsWith).findFirst()
                    .orElseThrow(() -> new IllegalArgumentException(key + " must end with "
                            + String.join(", ", extensions) + ", not '" + name + "'"));
            Path path = assetsDir.resolve(file);
            if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
                throw new IllegalArgumentException(key + ": file " + file + " not found in " + assetsDir);
            }
            try {
                if (Files.size(path) > maxKb * 1024L) {
                    throw new IllegalArgumentException(key + ": file " + file + " is larger than " + maxKb + " KB");
                }
                byte[] content = Files.readAllBytes(path);
                assets.put(file, new Asset(file, content, CONTENT_TYPES.get(extension), hash(content)));
                return file;
            } catch (IOException e) {
                throw new IllegalArgumentException(key + ": cannot read " + path + ": " + e.getMessage(), e);
            }
        }

        /**
         * Reads the dark-mode variant of a logo and returns its URL, or null if not set. The variant
         * only replaces a logo, so it needs the light one, which stays the fallback.
         */
        String darkLogo(String setting, String light, String name) {
            String dark = asset(setting + "-dark", name, IMAGES, 512);
            if (dark == null) {
                return null;
            }
            if (light == null) {
                throw new IllegalArgumentException("omb.branding." + setting + "-dark needs omb.branding." + setting
                        + ", which is shown when the dark variant does not apply");
            }
            return url(dark);
        }

        String url(String file) {
            return ASSET_PATH + file + "?v=" + assets.get(file).hash();
        }

        void checkContrast(String text, String textName, String background, String backgroundName) {
            double ratio = Contrast.ratio(text, background);
            if (ratio < Contrast.AA) {
                warnings.add(String.format(Locale.ROOT, "%s %s on %s %s has a contrast of %.1f:1, below the "
                        + "WCAG AA minimum of 4.5:1 for text", textName, text, backgroundName, background, ratio));
            }
        }
    }
}
