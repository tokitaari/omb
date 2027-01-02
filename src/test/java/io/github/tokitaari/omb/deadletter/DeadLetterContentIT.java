package io.github.tokitaari.omb.deadletter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;

import io.github.tokitaari.omb.support.BrokerClient;
import io.github.tokitaari.omb.support.TestInfrastructure;
import io.github.tokitaari.omb.ui.AuditLog;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The dead-letter page shows text as text and binary content as hex, and operators can download
 * the original bytes. See docs/testing/test-catalog.md (T-134).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=dl-content",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.dlc.in",
        "omb.routes[0].target.type=rabbitmq",
        "omb.routes[0].target.queue=omb.dlc.out",
        "omb.routes[0].redelivery.max-redeliveries=0",
        "omb.routes[0].dead-letter.type=smb",
        "omb.routes[0].dead-letter.connection=test",
        "omb.routes[0].dead-letter.directory=dlcontent"
})
@AutoConfigureMockMvc
@DirtiesContext
class DeadLetterContentIT {

    private static final byte[] PDF = {'%', 'P', 'D', 'F', '-', '1', '.', '7', '\n', (byte) 0xE2, (byte) 0xE3, 0, 0x7F,
            (byte) 0xFF};

    private static BrokerClient smb;

    @Autowired
    MockMvc mvc;

    @Autowired
    AuditLog auditLog;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @BeforeAll
    static void prepare() {
        smb = new BrokerClient();
        smb.writeSmbFile("dlcontent", "invoice-7.pdf", PDF);
        smb.writeSmbFile("dlcontent", "order-8.json", "{\"customer\": \"Müller\"}");
    }

    @AfterAll
    static void cleanUp() {
        smb.close();
    }

    /** T-134 */
    @Test
    void binaryContentIsShownAsHexAndTextAsText() throws Exception {
        String page = mvc.perform(get("/routes/dl-content/dead-letters").with(user("olga").roles("OPERATOR")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(page).contains("Binary content (14 bytes), shown as hex",
                "00000000  25 50 44 46 2d 31 2e 37  0a e2 e3 00 7f ff",
                "|%PDF-1.7......|",
                "{&quot;customer&quot;: &quot;Müller&quot;}",
                "/routes/dl-content/dead-letters/content?id=invoice-7.pdf",
                "/routes/dl-content/dead-letters/content?id=order-8.json");
    }

    /** T-134 */
    @Test
    void operatorsDownloadTheOriginalBytesAndTheDownloadIsAudited() throws Exception {
        MockHttpServletResponse download = mvc.perform(get("/routes/dl-content/dead-letters/content?id=invoice-7.pdf")
                        .with(user("olga").roles("OPERATOR")))
                .andExpect(status().isOk()).andReturn().getResponse();
        assertThat(download.getContentAsByteArray()).isEqualTo(PDF);
        assertThat(download.getContentType()).isEqualTo("application/octet-stream");
        assertThat(download.getHeader("Content-Disposition")).isEqualTo("attachment; filename=\"invoice-7.pdf\"");
        assertThat(download.getHeader("X-Content-Type-Options")).isEqualTo("nosniff");
        assertThat(download.getHeader("Cache-Control")).contains("no-store");

        assertThat(auditLog.recent(20)).anySatisfy(entry -> {
            assertThat(entry.username()).isEqualTo("olga");
            assertThat(entry.action()).isEqualTo("dead-letter.download");
            assertThat(entry.routeId()).isEqualTo("dl-content");
            assertThat(entry.target()).isEqualTo("invoice-7.pdf");
        });

        mvc.perform(get("/routes/dl-content/dead-letters/content?id=invoice-7.pdf").with(user("vera").roles("VIEWER")))
                .andExpect(status().isForbidden());
        mvc.perform(get("/routes/dl-content/dead-letters/content?id=missing.bin").with(user("olga").roles("OPERATOR")))
                .andExpect(status().isNotFound());
        mvc.perform(get("/routes/dl-content/dead-letters/content?id=../secret").with(user("olga").roles("OPERATOR")))
                .andExpect(result -> assertThat(result.getResponse().getStatus()).isBetween(400, 499));
    }
}
