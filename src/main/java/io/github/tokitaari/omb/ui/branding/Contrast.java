package io.github.tokitaari.omb.ui.branding;

/** Contrast of colors as defined by WCAG 2.2 (relative luminance). Colors are {@code #rrggbb}. */
final class Contrast {

    /** WCAG AA minimum for normal text. */
    static final double AA = 4.5;

    private Contrast() {
    }

    static double ratio(String first, String second) {
        double a = luminance(first);
        double b = luminance(second);
        return (Math.max(a, b) + 0.05) / (Math.min(a, b) + 0.05);
    }

    /** Black or white, whichever has more contrast on the given background. */
    static String readableTextOn(String background) {
        return ratio(background, "#000000") >= ratio(background, "#ffffff") ? "#000000" : "#ffffff";
    }

    private static double luminance(String hex) {
        int rgb = Integer.parseInt(hex.substring(1), 16);
        return 0.2126 * channel(rgb >> 16) + 0.7152 * channel(rgb >> 8) + 0.0722 * channel(rgb);
    }

    private static double channel(int value) {
        double c = (value & 0xff) / 255.0;
        return c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }
}
