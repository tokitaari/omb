package io.github.tokitaari.omb.ui.branding;

import java.time.Duration;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * Serves the theme style sheet and the configured branding files. They are open without login,
 * because the login page shows them. URLs have a content hash, so browsers can cache them.
 */
@RestController
public class BrandingController {

    /** SVG files can contain scripts. This policy stops them when a browser opens the file directly. */
    static final String SVG_POLICY = "default-src 'none'; style-src 'unsafe-inline'; img-src data:; sandbox";

    private static final CacheControl CACHE = CacheControl.maxAge(Duration.ofDays(1)).cachePublic();

    private final Branding branding;

    public BrandingController(Branding branding) {
        this.branding = branding;
    }

    @GetMapping(value = "/branding/theme.css", produces = "text/css;charset=UTF-8")
    ResponseEntity<String> theme() {
        return ResponseEntity.ok().cacheControl(CACHE).body(branding.themeCss());
    }

    @GetMapping("/branding/assets/{name}")
    ResponseEntity<byte[]> asset(@PathVariable String name) {
        return branding.asset(name)
                .map(asset -> {
                    ResponseEntity.BodyBuilder response = ResponseEntity.ok().cacheControl(CACHE)
                            .contentType(MediaType.parseMediaType(asset.contentType()));
                    if (asset.contentType().startsWith("image/svg")) {
                        response.header("Content-Security-Policy", SVG_POLICY);
                    }
                    return response.header(HttpHeaders.ETAG, "\"" + asset.hash() + "\"").body(asset.content());
                })
                .orElseGet(() -> ResponseEntity.notFound().build());
    }
}
