package io.github.tokitaari.omb.ui;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;

import io.github.tokitaari.omb.support.TestCertificates;
import io.github.tokitaari.omb.support.TestCertificates.Authority;
import io.github.tokitaari.omb.support.TestInfrastructure;
import io.github.tokitaari.omb.tls.TlsCertificateMetrics;
import io.github.tokitaari.omb.tools.HealthProbe;
import io.micrometer.core.instrument.MeterRegistry;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalManagementPort;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * HTTPS with the settings that the role omb_rhel writes. The web port has no HTTP, the management port
 * stays HTTP for {@link HealthProbe}, and the expiry metric has the certificate.
 * See docs/testing/test-catalog.md (T-384).
 */
@SpringBootTest(webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "management.server.port=0",
        "server.ssl.bundle=web",
        "server.ssl.enabled-protocols=TLSv1.3,TLSv1.2",
        "management.server.ssl.enabled=false"
})
class HttpsIT {

    private static final Authority CA = TestCertificates.authority("Web CA", Duration.ofDays(365));

    @LocalServerPort
    int port;

    @LocalManagementPort
    int managementPort;

    @Autowired
    MeterRegistry registry;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) throws Exception {
        TestInfrastructure.register(registry);
        Path folder = Files.createTempDirectory("omb-https");
        CA.server("localhost", List.of("localhost"), Duration.ofDays(40)).writePem(folder);
        registry.add("spring.ssl.bundle.pem.web.keystore.certificate", () -> "file:" + folder.resolve("tls.crt"));
        registry.add("spring.ssl.bundle.pem.web.keystore.private-key", () -> "file:" + folder.resolve("tls.key"));
    }

    private static HttpResponse<String> get(String url) throws Exception {
        KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
        trusted.load(null, null);
        trusted.setCertificateEntry("ca", CA.certificate());
        TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        trust.init(trusted);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trust.getTrustManagers(), null);
        HttpClient client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).sslContext(context).build();
        return client.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void theLoginPageUsesHttpsAndASecureCookie() throws Exception {
        HttpResponse<String> page = get("https://localhost:" + port + "/login");
        assertThat(page.statusCode()).isEqualTo(200);
        assertThat(page.headers().firstValue("Set-Cookie").orElseThrow()).contains("; Secure");
        assertThat(page.headers().firstValue("Strict-Transport-Security")).isPresent();
    }

    @Test
    void httpOnTheSamePortGivesNoPage() throws Exception {
        HttpResponse<String> page = get("http://localhost:" + port + "/login");
        assertThat(page.statusCode()).isEqualTo(400);
        assertThat(page.body()).doesNotContain("<form");
    }

    @Test
    void theManagementPortStaysHttpForTheHealthCheck() throws Exception {
        assertThat(get("http://localhost:" + managementPort + "/actuator/health/liveness").statusCode()).isEqualTo(200);
    }

    @Test
    void theExpiryMetricHasTheCertificateOfTheWebUi() {
        assertThat(registry.get(TlsCertificateMetrics.NAME).tags("system", "web", "connection", "default",
                "certificate", "server").gauge().value()).isCloseTo(Duration.ofDays(40).toSeconds(), within(2.0 * 3600));
    }
}
