package io.github.tokitaari.omb.configstore;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.jayway.jsonpath.JsonPath;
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
 * File mode (default): the configuration comes from files (Git, Helm) and can be exported and
 * validated, but not changed at runtime. See docs/testing/test-catalog.md (T-60, T-71).
 */
@SpringBootTest(properties = {
        "omb.routes[0].id=file-route",
        "omb.routes[0].source.type=rabbitmq",
        "omb.routes[0].source.queue=omb.fm.in",
        "omb.routes[0].target.type=smb",
        "omb.routes[0].target.connection=test",
        "omb.routes[0].target.directory=fm"
})
@AutoConfigureMockMvc
@DirtiesContext
class ConfigFileModeIT {

    @Autowired
    MockMvc mvc;

    @DynamicPropertySource
    static void infrastructure(DynamicPropertyRegistry registry) {
        TestInfrastructure.register(registry);
    }

    @Test
    void configurationIsReadOnlyAndPasswordsAreMaskedOnExport() throws Exception {
        String yaml = mvc.perform(get("/api/config").with(user("ada").roles("ADMIN")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(yaml).contains("id: file-route", "password: '******'")
                .doesNotContain(TestInfrastructure.SMB_PASSWORD);

        assertThat(mvc.perform(get("/api/config/mode").with(user("ada").roles("ADMIN")))
                .andReturn().getResponse().getContentAsString()).contains("file");

        String refused = mvc.perform(put("/api/config").with(user("ada").roles("ADMIN")).with(csrf())
                        .contentType("application/yaml").content("omb: {routes: []}"))
                .andExpect(status().isConflict()).andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<String>read(refused, "$.error")).contains("omb.config.source=file");

        String valid = mvc.perform(post("/api/config/validate").with(user("ada").roles("ADMIN")).with(csrf())
                        .contentType("application/yaml").content("omb: {routes: []}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<Boolean>read(valid, "$.valid")).isTrue();
    }

    @Test
    void theEditorValidatesButCannotApply() throws Exception {
        String page = mvc.perform(get("/config").with(user("ada").roles("ADMIN")))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(page).contains("Files · read-only", "id: file-route", "Validate")
                .doesNotContain(">Apply<").doesNotContain(TestInfrastructure.SMB_PASSWORD);

        String refused = mvc.perform(post("/config/apply").with(user("ada").roles("ADMIN")).with(csrf())
                        .param("draft", "omb: {routes: []}").param("format", "yaml"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        assertThat(refused).contains("omb.config.source=file");
    }
}
