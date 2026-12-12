package io.github.tokitaari.omb.build;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.InputStream;
import java.util.List;
import java.util.Map;

import com.jayway.jsonpath.JsonPath;
import org.junit.jupiter.api.Test;

/**
 * Every build makes a CycloneDX software bill of materials at META-INF/sbom/application.cdx.json;
 * the release workflow attaches it to the GitHub release. See docs/testing/test-catalog.md (T-172).
 */
class SbomTest {

    @Test
    void theBuildMakesACycloneDxSbomOfTheApplication() throws Exception {
        try (InputStream sbom = getClass().getResourceAsStream("/META-INF/sbom/application.cdx.json")) {
            assertThat(sbom).as("META-INF/sbom/application.cdx.json on the classpath").isNotNull();
            Object json = JsonPath.parse(sbom).json();
            assertThat(JsonPath.<String>read(json, "$.bomFormat")).isEqualTo("CycloneDX");
            assertThat(JsonPath.<String>read(json, "$.metadata.component.name")).isEqualTo("omb");
            List<Map<String, Object>> protonJ = JsonPath.read(json, "$.components[?(@.name == 'proton-j')]");
            assertThat(protonJ).extracting(c -> c.get("version")).containsExactly("0.35.0");
        }
    }
}
