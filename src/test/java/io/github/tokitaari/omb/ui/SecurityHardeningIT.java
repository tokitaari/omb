package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThat;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.tokitaari.omb.support.TestInfrastructure;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The web UI over real HTTP. The bridge throttles failed logins. Pages have security headers and no
 * inline code. Behind a TLS proxy, the session cookie is Secure.
 * See docs/testing/test-catalog.md (T-152 to T-154).
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "omb.ui.login.max-failures=3",
        "omb.ui.login.max-address-failures=6"
})
class SecurityHardeningIT {

    private static final Pattern CSRF = Pattern.compile("name=\"_csrf\" value=\"([^\"]+)\"");

    @LocalServerPort
    int port;

    @Autowired
    AuditLog auditLog;

    private final HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
        BCryptPasswordEncoder bcrypt = new BCryptPasswordEncoder();
        registry.add("omb.ui.users[0].username", () -> "sadmin");
        registry.add("omb.ui.users[0].password", () -> "{bcrypt}" + bcrypt.encode("sadmin-pass"));
        registry.add("omb.ui.users[0].roles", () -> "ADMIN");
        registry.add("omb.ui.users[1].username", () -> "sview");
        registry.add("omb.ui.users[1].password", () -> "{bcrypt}" + bcrypt.encode("sview-pass"));
        registry.add("omb.ui.users[1].roles", () -> "VIEWER");
    }

    /** Logs in with the form; the client address is set through X-Forwarded-For from the trusted local proxy. */
    private HttpResponse<String> formLogin(String user, String password, String clientAddress) throws Exception {
        HttpResponse<String> page = send(HttpRequest.newBuilder(uri("/login"))
                .header("X-Forwarded-For", clientAddress).GET());
        String cookie = page.headers().firstValue("Set-Cookie").orElseThrow().split(";")[0];
        Matcher csrf = CSRF.matcher(page.body());
        assertThat(csrf.find()).isTrue();
        String form = "username=" + URLEncoder.encode(user, StandardCharsets.UTF_8) + "&password="
                + URLEncoder.encode(password, StandardCharsets.UTF_8) + "&_csrf=" + csrf.group(1);
        return send(HttpRequest.newBuilder(uri("/login")).header("Cookie", cookie)
                .header("X-Forwarded-For", clientAddress)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .POST(HttpRequest.BodyPublishers.ofString(form)));
    }

    private HttpResponse<String> basic(String user, String password, String clientAddress) throws Exception {
        return send(HttpRequest.newBuilder(uri("/api/config/mode")).header("X-Forwarded-For", clientAddress)
                .header("Authorization", "Basic " + Base64.getEncoder()
                        .encodeToString((user + ":" + password).getBytes(StandardCharsets.UTF_8))).GET());
    }

    private HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    private URI uri(String path) {
        return URI.create("http://localhost:" + port + path);
    }

    // T-152
    @Test
    void repeatedFailedLoginsLockTheUserNameForThatClient() throws Exception {
        for (int i = 0; i < 3; i++) {
            assertThat(formLogin("sadmin", "wrong", "203.0.113.5").headers().firstValue("Location").orElseThrow())
                    .endsWith("/login?error");
        }
        // Locked: even the right password is not checked.
        assertThat(formLogin("sadmin", "sadmin-pass", "203.0.113.5").headers().firstValue("Location").orElseThrow())
                .endsWith("/login?locked=15");
        HttpResponse<String> api = basic("sadmin", "sadmin-pass", "203.0.113.5");
        assertThat(api.statusCode()).isEqualTo(429);
        assertThat(Long.parseLong(api.headers().firstValue("Retry-After").orElseThrow())).isBetween(890L, 901L);
        // The same user from another client, and another user from this client, can still log in.
        assertThat(formLogin("sadmin", "sadmin-pass", "203.0.113.6").headers().firstValue("Location").orElseThrow())
                .doesNotContain("error", "locked");
        assertThat(basic("sview", "sview-pass", "203.0.113.5").statusCode()).isEqualTo(403);

        HttpResponse<String> page = send(HttpRequest.newBuilder(uri("/login?locked=15")).GET());
        assertThat(page.body()).contains("Too many failed logins. Try again in 15 minutes.");
        assertThat(send(HttpRequest.newBuilder(uri("/login?locked=%3Cb%3Ex")).GET()).body())
                .doesNotContain("Too many failed logins", "<b>x");

        List<AuditLog.Entry> entries = auditLog.recent(20);
        assertThat(entries).anySatisfy(e -> {
            assertThat(e.action()).isEqualTo("login.locked");
            assertThat(e.username()).isEqualTo("sadmin");
            assertThat(e.target()).isEqualTo("203.0.113.5");
        });
        assertThat(entries).anySatisfy(e -> assertThat(e.detail()).contains("(from 203.0.113.5)"));
    }

    // T-152
    @Test
    void aClientTryingManyUserNamesIsLocked() throws Exception {
        for (int i = 0; i < 6; i++) {
            basic("guess" + i, "x", "203.0.113.77");
        }
        assertThat(basic("sadmin", "sadmin-pass", "203.0.113.77").statusCode()).isEqualTo(429);
        assertThat(basic("sadmin", "sadmin-pass", "203.0.113.78").statusCode()).isEqualTo(200);
    }

    // T-153
    @Test
    void pagesCarrySecurityHeadersAndNoInlineCode() throws Exception {
        HttpResponse<String> login = send(HttpRequest.newBuilder(uri("/login")).GET());
        assertThat(login.headers().firstValue("Content-Security-Policy")).contains(
                "default-src 'self'; script-src 'self'; style-src 'self'; img-src 'self' data:; font-src 'self';"
                        + " connect-src 'self'; object-src 'none'; base-uri 'self'; form-action 'self';"
                        + " frame-ancestors 'none'");
        assertThat(login.headers().firstValue("Referrer-Policy")).contains("same-origin");
        assertThat(login.headers().firstValue("Permissions-Policy")).hasValueSatisfying(v ->
                assertThat(v).contains("camera=()"));
        assertThat(login.headers().firstValue("X-Frame-Options")).contains("DENY");
        assertThat(login.headers().firstValue("X-Content-Type-Options")).contains("nosniff");
        assertThat(send(HttpRequest.newBuilder(uri("/js/omb.js")).GET()).statusCode()).isEqualTo(200);

        Pattern inline = Pattern.compile("<script(?![^>]*\\ssrc=)[^>]*>|\\son[a-z]+=|style=\"|javascript:");
        for (String path : new String[] {"/login", "/", "/config", "/audit"}) {
            String body = send(HttpRequest.newBuilder(uri(path)).header("Authorization", "Basic "
                    + Base64.getEncoder().encodeToString("sadmin:sadmin-pass".getBytes(StandardCharsets.UTF_8)))
                    .header("X-Forwarded-For", "198.51.100.1").GET()).body();
            assertThat(inline.matcher(body).find()).as(path).isFalse();
        }
    }

    // T-154
    @Test
    void behindATlsProxyTheSessionCookieIsSecure() throws Exception {
        HttpResponse<String> plain = send(HttpRequest.newBuilder(uri("/login")).GET());
        String plainCookie = plain.headers().firstValue("Set-Cookie").orElseThrow();
        assertThat(plainCookie).contains("HttpOnly", "SameSite=Lax").doesNotContain("Secure");

        HttpResponse<String> proxied = send(HttpRequest.newBuilder(uri("/login"))
                .header("X-Forwarded-Proto", "https").header("X-Forwarded-For", "198.51.100.2").GET());
        assertThat(proxied.headers().firstValue("Set-Cookie").orElseThrow())
                .contains("Secure", "HttpOnly", "SameSite=Lax");
        assertThat(proxied.headers().firstValue("Strict-Transport-Security")).isPresent();

        HttpResponse<String> redirect = send(HttpRequest.newBuilder(uri("/"))
                .header("X-Forwarded-Proto", "https").header("X-Forwarded-Host", "omb.example.com")
                .header("X-Forwarded-For", "198.51.100.2").GET());
        // Relative, so the browser stays on https; the OIDC redirect URI is built from the same request.
        assertThat(redirect.headers().firstValue("Location")).contains("/login");
    }
}
