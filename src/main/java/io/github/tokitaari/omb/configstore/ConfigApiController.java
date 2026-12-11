package io.github.tokitaari.omb.configstore;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.tokitaari.omb.config.ConfigFormat;
import org.springframework.core.io.ClassPathResource;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * REST API for the route configuration (admins only). Bodies are YAML or JSON, chosen by the
 * Content-Type header or the {@code format} parameter.
 */
@RestController
@RequestMapping("/api/config")
public class ConfigApiController {

    private static final MediaType YAML = MediaType.parseMediaType("application/yaml");

    private final ConfigService config;

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(ConfigApiController.class);

    public ConfigApiController(ConfigService config) {
        this.config = config;
    }

    @GetMapping
    public ResponseEntity<String> export(@RequestParam(defaultValue = "yaml") String format) {
        ConfigFormat chosen = ConfigFormat.of(format);
        return ResponseEntity.ok()
                .contentType(chosen == ConfigFormat.JSON ? MediaType.APPLICATION_JSON : YAML)
                .header(HttpHeaders.CONTENT_DISPOSITION, "inline; filename=\"omb-config."
                        + (chosen == ConfigFormat.JSON ? "json" : "yaml") + "\"")
                .header("X-Omb-Config-Version", Long.toString(config.activeVersion()))
                .body(config.export(chosen));
    }

    @GetMapping(value = "/schema", produces = "application/schema+json")
    public String schema() throws IOException {
        return new ClassPathResource("config-schema/omb-config.schema.json").getContentAsString(StandardCharsets.UTF_8);
    }

    @GetMapping("/mode")
    public Map<String, Object> mode() {
        Map<String, Object> mode = new LinkedHashMap<>();
        mode.put("source", config.source().name().toLowerCase());
        mode.put("editable", config.editable());
        mode.put("activeVersion", config.activeVersion());
        return mode;
    }

    @PostMapping("/validate")
    public ConfigService.Validation validate(@RequestBody String body, @RequestParam(required = false) String format,
            @RequestHeader(value = HttpHeaders.CONTENT_TYPE, required = false) String contentType) {
        return config.validate(body, format(format, contentType));
    }

    @PostMapping("/test")
    public List<ConnectionTester.Check> test(@RequestBody String body, @RequestParam(required = false) String format,
            @RequestHeader(value = HttpHeaders.CONTENT_TYPE, required = false) String contentType,
            Authentication user) {
        return config.testConnections(body, format(format, contentType), user.getName());
    }

    @PutMapping
    public ConfigService.Applied apply(@RequestBody String body, @RequestParam(required = false) String format,
            @RequestParam(required = false) String comment,
            @RequestHeader(value = HttpHeaders.CONTENT_TYPE, required = false) String contentType,
            Authentication user) {
        return config.apply(body, format(format, contentType), user.getName(), comment);
    }

    @GetMapping("/versions")
    public List<ConfigStore.VersionInfo> versions() {
        return config.versions();
    }

    @GetMapping("/versions/{version}")
    public ConfigStore.Version version(@PathVariable long version) {
        return config.version(version);
    }

    @PostMapping("/versions/{version}/restore")
    public ConfigService.Applied restore(@PathVariable long version, Authentication user) {
        return config.restore(version, user.getName());
    }

    @ExceptionHandler(ConfigInvalidException.class)
    ResponseEntity<Map<String, Object>> invalid(ConfigInvalidException e) {
        return ResponseEntity.badRequest().body(Map.of("errors", e.errors()));
    }

    @ExceptionHandler({ConfigReadOnlyException.class, ConfigApplyException.class})
    ResponseEntity<Map<String, Object>> conflict(RuntimeException e) {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", e.getMessage()));
    }

    @ExceptionHandler(ConfigVersionNotFoundException.class)
    ResponseEntity<Map<String, Object>> notFound(ConfigVersionNotFoundException e) {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", e.getMessage()));
    }

    /** Anything else: the details go to the log only, the caller gets a reference to find them. */
    @ExceptionHandler(RuntimeException.class)
    ResponseEntity<Map<String, Object>> unexpected(RuntimeException e) {
        String reference = java.util.UUID.randomUUID().toString();
        LOG.error("Configuration API error, reference {}", reference, e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body(Map.of("error",
                "Internal error; the bridge log has the details under reference " + reference + "."));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, Object>> badRequest(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("errors", List.of(e.getMessage())));
    }

    private static ConfigFormat format(String format, String contentType) {
        if (format != null && !format.isBlank()) {
            return ConfigFormat.of(format);
        }
        return contentType != null && contentType.toLowerCase().contains("json") ? ConfigFormat.JSON : ConfigFormat.YAML;
    }
}
