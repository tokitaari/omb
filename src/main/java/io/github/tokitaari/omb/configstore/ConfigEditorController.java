package io.github.tokitaari.omb.configstore;

import java.security.Principal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.github.tokitaari.omb.config.BridgeRouteDefinition;
import io.github.tokitaari.omb.config.ConfigCodec;
import io.github.tokitaari.omb.config.ConfigFormat;
import io.github.tokitaari.omb.config.IbmMqConnection;
import io.github.tokitaari.omb.config.DefaultConnections;
import io.github.tokitaari.omb.config.NamedConnections;
import io.github.tokitaari.omb.config.RabbitMqConnection;
import io.github.tokitaari.omb.config.OmbProperties;
import io.github.tokitaari.omb.config.TlsSettings;
import io.github.tokitaari.omb.ui.RouteOverview;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The configuration editor (admins only). The draft lives in the page; the forms, the format
 * switch and validation work on the draft and change nothing until <em>Apply</em>.
 */
@Controller
public class ConfigEditorController {

    /** A route row of the draft. */
    public record RouteRow(String id, String source, String target, String deadLetter) {
    }

    /** An SMB connection row of the draft. */
    public record SmbRow(String name, String host, int port, String share, String username) {
    }

    /** An SFTP connection as listed in the editor, without passwords. */
    public record SftpRow(String name, String address, String username, String hostKey) {
    }

    /** A Service Bus connection as listed in the editor: how it signs in, without secrets. */
    public record ServiceBusRow(String name, String signIn) {
    }

    /**
     * A RabbitMQ or IBM MQ connection as listed in the editor, without secrets. The connection
     * {@code default} comes from the deployment settings and cannot be edited here.
     */
    public record NamedRow(String name, String address, String user, String tls, boolean deployment) {
    }

    /** One line of a unified diff with its CSS class: add, del, hunk or context. */
    public record DiffLine(String css, String text) {
    }

    private static final String WORKSPACE = "config :: workspace";
    private static final String RESULT = "config :: result";

    private final ConfigService config;
    private final DraftEditor editor;
    private final ConfigCodec codec;
    private final Environment environment;

    public ConfigEditorController(ConfigService config, DraftEditor editor, ConfigCodec codec, Environment environment) {
        this.config = config;
        this.editor = editor;
        this.codec = codec;
        this.environment = environment;
    }

    @GetMapping("/config")
    String page(Model model) {
        workspace(model, config.export(ConfigFormat.YAML), ConfigFormat.YAML);
        return "config";
    }

    @PostMapping("/config/draft/format")
    String format(@RequestParam String draft, @RequestParam String format, @RequestParam String to, Model model) {
        ConfigFormat from = ConfigFormat.of(format);
        ConfigFormat target = ConfigFormat.of(to);
        ConfigCodec.Result read = codec.read(draft, from);
        if (!read.valid()) {
            workspace(model, draft, from);
            model.addAttribute("formErrors", errorsWith("The text has errors; fix them before switching the format.",
                    read.errors()));
            return WORKSPACE;
        }
        workspace(model, codec.write(read.config(), target), target);
        return WORKSPACE;
    }

    @PostMapping("/config/draft/route-form")
    String routeForm(@RequestParam String draft, @RequestParam String format,
            @RequestParam(required = false) String id, Model model) {
        ConfigFormat f = ConfigFormat.of(format);
        workspace(model, draft, f);
        Map<String, String> fields = id == null || id.isBlank() ? new LinkedHashMap<>(Map.of(
                "source.type", "rabbitmq", "target.type", "rabbitmq")) : editor.routeFields(draft, f, id);
        openForm(model, "route", id, fields);
        return WORKSPACE;
    }

    @PostMapping("/config/draft/route")
    String saveRoute(@RequestParam String draft, @RequestParam String format,
            @RequestParam(defaultValue = "") String originalId, @RequestParam Map<String, String> params, Model model) {
        ConfigFormat f = ConfigFormat.of(format);
        Map<String, String> fields = fields(params, "route.");
        DraftEditor.Edit edit = editor.putRoute(draft, f, originalId, fields);
        return afterEdit(model, edit, f, "route", originalId, fields);
    }

    @PostMapping("/config/draft/route/remove")
    String removeRoute(@RequestParam String draft, @RequestParam String format, @RequestParam String id, Model model) {
        ConfigFormat f = ConfigFormat.of(format);
        return afterEdit(model, editor.removeRoute(draft, f, id), f, null, null, null);
    }

    @PostMapping("/config/draft/smb-form")
    String smbForm(@RequestParam String draft, @RequestParam String format,
            @RequestParam(required = false) String name, Model model) {
        ConfigFormat f = ConfigFormat.of(format);
        workspace(model, draft, f);
        openForm(model, "smb", name, name == null || name.isBlank() ? new LinkedHashMap<>()
                : editor.smbFields(draft, f, name));
        return WORKSPACE;
    }

    @PostMapping("/config/draft/smb")
    String saveSmb(@RequestParam String draft, @RequestParam String format,
            @RequestParam(defaultValue = "") String originalId, @RequestParam Map<String, String> params, Model model) {
        ConfigFormat f = ConfigFormat.of(format);
        Map<String, String> fields = fields(params, "smb.");
        return afterEdit(model, editor.putSmb(draft, f, originalId, fields), f, "smb", originalId, fields);
    }

    @PostMapping("/config/draft/smb/remove")
    String removeSmb(@RequestParam String draft, @RequestParam String format, @RequestParam String name,
            Model model) {
        ConfigFormat f = ConfigFormat.of(format);
        return afterEdit(model, editor.removeSmb(draft, f, name), f, null, null, null);
    }

    @PostMapping("/config/draft/sftp-form")
    String sftpForm(@RequestParam String draft, @RequestParam String format,
            @RequestParam(required = false) String name, Model model) {
        ConfigFormat f = ConfigFormat.of(format);
        workspace(model, draft, f);
        openForm(model, "sftp", name, name == null || name.isBlank() ? new LinkedHashMap<>()
                : editor.sftpFields(draft, f, name));
        return WORKSPACE;
    }

    @PostMapping("/config/draft/sftp")
    String saveSftp(@RequestParam String draft, @RequestParam String format,
            @RequestParam(defaultValue = "") String originalId, @RequestParam Map<String, String> params, Model model) {
        ConfigFormat f = ConfigFormat.of(format);
        Map<String, String> fields = fields(params, "sftp.");
        return afterEdit(model, editor.putSftp(draft, f, originalId, fields), f, "sftp", originalId, fields);
    }

    @PostMapping("/config/draft/sftp/remove")
    String removeSftp(@RequestParam String draft, @RequestParam String format, @RequestParam String name,
            Model model) {
        ConfigFormat f = ConfigFormat.of(format);
        return afterEdit(model, editor.removeSftp(draft, f, name), f, null, null, null);
    }

    @PostMapping("/config/draft/servicebus-form")
    String serviceBusForm(@RequestParam String draft, @RequestParam String format,
            @RequestParam(required = false) String name, Model model) {
        ConfigFormat f = ConfigFormat.of(format);
        workspace(model, draft, f);
        openForm(model, "servicebus", name, name == null || name.isBlank() ? new LinkedHashMap<>()
                : editor.serviceBusFields(draft, f, name));
        return WORKSPACE;
    }

    @PostMapping("/config/draft/servicebus")
    String saveServiceBus(@RequestParam String draft, @RequestParam String format,
            @RequestParam(defaultValue = "") String originalId, @RequestParam Map<String, String> params, Model model) {
        ConfigFormat f = ConfigFormat.of(format);
        Map<String, String> fields = fields(params, "servicebus.");
        return afterEdit(model, editor.putServiceBus(draft, f, originalId, fields), f, "servicebus", originalId, fields);
    }

    @PostMapping("/config/draft/servicebus/remove")
    String removeServiceBus(@RequestParam String draft, @RequestParam String format, @RequestParam String name,
            Model model) {
        ConfigFormat f = ConfigFormat.of(format);
        return afterEdit(model, editor.removeServiceBus(draft, f, name), f, null, null, null);
    }

    @PostMapping("/config/draft/rabbitmq-form")
    String rabbitMqForm(@RequestParam String draft, @RequestParam String format,
            @RequestParam(required = false) String name, Model model) {
        ConfigFormat f = ConfigFormat.of(format);
        workspace(model, draft, f);
        openForm(model, "rabbitmq", name, name == null || name.isBlank() ? new LinkedHashMap<>()
                : editor.rabbitMqFields(draft, f, name));
        return WORKSPACE;
    }

    @PostMapping("/config/draft/rabbitmq")
    String saveRabbitMq(@RequestParam String draft, @RequestParam String format,
            @RequestParam(defaultValue = "") String originalId, @RequestParam Map<String, String> params, Model model) {
        ConfigFormat f = ConfigFormat.of(format);
        Map<String, String> fields = fields(params, "rabbitmq.");
        return afterEdit(model, editor.putRabbitMq(draft, f, originalId, fields), f, "rabbitmq", originalId, fields);
    }

    @PostMapping("/config/draft/rabbitmq/remove")
    String removeRabbitMq(@RequestParam String draft, @RequestParam String format, @RequestParam String name,
            Model model) {
        ConfigFormat f = ConfigFormat.of(format);
        return afterEdit(model, editor.removeRabbitMq(draft, f, name), f, null, null, null);
    }

    @PostMapping("/config/draft/ibmmq-form")
    String ibmMqForm(@RequestParam String draft, @RequestParam String format,
            @RequestParam(required = false) String name, Model model) {
        ConfigFormat f = ConfigFormat.of(format);
        workspace(model, draft, f);
        openForm(model, "ibmmq", name, name == null || name.isBlank() ? new LinkedHashMap<>()
                : editor.ibmMqFields(draft, f, name));
        return WORKSPACE;
    }

    @PostMapping("/config/draft/ibmmq")
    String saveIbmMq(@RequestParam String draft, @RequestParam String format,
            @RequestParam(defaultValue = "") String originalId, @RequestParam Map<String, String> params, Model model) {
        ConfigFormat f = ConfigFormat.of(format);
        Map<String, String> fields = fields(params, "ibmmq.");
        return afterEdit(model, editor.putIbmMq(draft, f, originalId, fields), f, "ibmmq", originalId, fields);
    }

    @PostMapping("/config/draft/ibmmq/remove")
    String removeIbmMq(@RequestParam String draft, @RequestParam String format, @RequestParam String name,
            Model model) {
        ConfigFormat f = ConfigFormat.of(format);
        return afterEdit(model, editor.removeIbmMq(draft, f, name), f, null, null, null);
    }

    @PostMapping("/config/draft/cancel")
    String cancel(@RequestParam String draft, @RequestParam String format, Model model) {
        workspace(model, draft, ConfigFormat.of(format));
        return WORKSPACE;
    }

    @PostMapping("/config/validate")
    String validate(@RequestParam String draft, @RequestParam String format, Model model) {
        ConfigService.Validation validation = config.validate(draft, ConfigFormat.of(format));
        model.addAttribute("validation", validation);
        model.addAttribute("diff", diff(validation.diff()));
        return RESULT;
    }

    @PostMapping("/config/test")
    String test(@RequestParam String draft, @RequestParam String format, Model model, java.security.Principal user) {
        try {
            model.addAttribute("checks", config.testConnections(draft, ConfigFormat.of(format), user.getName()));
        } catch (ConfigInvalidException e) {
            model.addAttribute("validation", new ConfigService.Validation(false, e.errors(), null, List.of()));
        }
        return RESULT;
    }

    @PostMapping("/config/apply")
    String apply(@RequestParam String draft, @RequestParam String format,
            @RequestParam(defaultValue = "") String comment, Principal user, Model model, RedirectAttributes flash) {
        ConfigFormat f = ConfigFormat.of(format);
        try {
            ConfigService.Applied applied = config.apply(draft, f, user.getName(), comment.isBlank() ? null : comment);
            flash.addFlashAttribute("message", applied.changes().isEmpty()
                    ? "No changes; version " + applied.version() + " stays active."
                    : "Version " + applied.version() + " is active: " + String.join(", ", applied.changes()));
            return "redirect:/config";
        } catch (ConfigInvalidException e) {
            model.addAttribute("validation", new ConfigService.Validation(false, e.errors(), null, List.of()));
        } catch (ConfigReadOnlyException | ConfigApplyException e) {
            model.addAttribute("error", e.getMessage());
        }
        workspace(model, draft, f);
        model.addAttribute("comment", comment);
        return "config";
    }

    @GetMapping("/config/versions/{version}")
    String version(@PathVariable long version, Model model) {
        ConfigStore.Version stored = config.version(version);
        model.addAttribute("version", stored);
        model.addAttribute("diff", diff(stored.diff()));
        model.addAttribute("editable", config.editable());
        return "config-version";
    }

    @PostMapping("/config/versions/{version}/restore")
    String restore(@PathVariable long version, Principal user, RedirectAttributes flash) {
        try {
            ConfigService.Applied applied = config.restore(version, user.getName());
            flash.addFlashAttribute("message", "Version " + applied.version() + " is active: "
                    + (applied.changes().isEmpty() ? "no changes" : String.join(", ", applied.changes())));
        } catch (RuntimeException e) {
            flash.addFlashAttribute("error", "Restoring version " + version + " failed: " + e.getMessage());
        }
        return "redirect:/config";
    }

    // ---- model ---------------------------------------------------------------------------

    private String afterEdit(Model model, DraftEditor.Edit edit, ConfigFormat format, String form, String original,
            Map<String, String> fields) {
        workspace(model, edit.text(), format);
        if (!edit.errors().isEmpty()) {
            model.addAttribute("formErrors", edit.errors());
            if (form != null) {
                openForm(model, form, original, fields);
            }
        } else {
            model.addAttribute("formMessage", "Draft changed. Validate and apply to put it into operation.");
        }
        return WORKSPACE;
    }

    private void openForm(Model model, String kind, String original, Map<String, String> fields) {
        model.addAttribute("form", kind);
        model.addAttribute("formOriginal", original == null ? "" : original);
        model.addAttribute("fields", fields);
    }

    private void workspace(Model model, String draft, ConfigFormat format) {
        model.addAttribute("draft", draft);
        model.addAttribute("format", format.name().toLowerCase());
        model.addAttribute("source", config.source().name().toLowerCase());
        model.addAttribute("editable", config.editable());
        model.addAttribute("activeVersion", config.activeVersion());
        model.addAttribute("versions", config.versions());
        ConfigCodec.Result read = codec.read(draft, format);
        List<RouteRow> routes = new ArrayList<>();
        List<SmbRow> smb = new ArrayList<>();
        List<SftpRow> sftp = new ArrayList<>();
        List<ServiceBusRow> servicebus = new ArrayList<>();
        List<NamedRow> rabbitmq = new ArrayList<>(List.of(defaultRabbitMq()));
        List<NamedRow> ibmmq = new ArrayList<>(List.of(defaultIbmMq()));
        if (read.valid()) {
            OmbProperties draftConfig = read.config();
            for (BridgeRouteDefinition route : draftConfig.routes()) {
                routes.add(new RouteRow(route.id(), RouteOverview.describe(route.source()),
                        RouteOverview.describe(route.target()),
                        route.deadLetter() == null ? null : RouteOverview.describe(route.deadLetter())));
            }
            draftConfig.smb().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> smb.add(
                    new SmbRow(e.getKey(), e.getValue().host(), e.getValue().port(), e.getValue().share(),
                            e.getValue().username())));
            model.addAttribute("smbNames", draftConfig.smb().keySet().stream().sorted().toList());
            draftConfig.sftp().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> sftp.add(
                    new SftpRow(e.getKey(), e.getValue().host() + ":" + e.getValue().port(), e.getValue().username(),
                            String.join(", ", e.getValue().hostKeys().stream().map(k -> k.fingerprint()).toList()))));
            model.addAttribute("sftpNames", draftConfig.sftp().keySet().stream().sorted().toList());
            draftConfig.servicebus().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> servicebus.add(
                    new ServiceBusRow(e.getKey(), e.getValue().usesEntraId()
                            ? "Entra ID, " + e.getValue().namespace()
                            : "connection string " + e.getValue().connectionString())));
            model.addAttribute("serviceBusNames", draftConfig.servicebus().keySet().stream().sorted().toList());
            draftConfig.rabbitmq().connections().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
                RabbitMqConnection c = e.getValue();
                rabbitmq.add(new NamedRow(e.getKey(), c.host() + ":" + c.port() + c.virtualHost()
                        .replaceFirst("^(?!/)", "/"), c.username(), tlsLabel(c.tls()), false));
            });
            model.addAttribute("rabbitMqNames", draftConfig.rabbitmq().connections().keySet().stream().sorted().toList());
            draftConfig.ibmmq().connections().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(e -> {
                IbmMqConnection c = e.getValue();
                ibmmq.add(new NamedRow(e.getKey(), c.queueManager() + " at " + c.connName(), c.user(), tlsLabel(c.tls()),
                        false));
            });
            model.addAttribute("ibmMqNames", draftConfig.ibmmq().connections().keySet().stream().sorted().toList());
        } else {
            model.addAttribute("draftErrors", read.errors());
            model.addAttribute("smbNames", List.of());
            model.addAttribute("sftpNames", List.of());
            model.addAttribute("serviceBusNames", List.of());
            model.addAttribute("rabbitMqNames", List.of());
            model.addAttribute("ibmMqNames", List.of());
        }
        model.addAttribute("rabbitmq", rabbitmq);
        model.addAttribute("defaultRabbitMqOn", DefaultConnections.of(environment).rabbitMq());
        model.addAttribute("defaultIbmMqOn", DefaultConnections.of(environment).ibmMq());
        model.addAttribute("ibmmq", ibmmq);
        model.addAttribute("routes", routes);
        model.addAttribute("smb", smb);
        model.addAttribute("sftp", sftp);
        model.addAttribute("servicebus", servicebus);
    }

    /** The RabbitMQ broker of the deployment settings (spring.rabbitmq.*), shown read-only. */
    private NamedRow defaultRabbitMq() {
        if (!DefaultConnections.of(environment).rabbitMq()) {
            return switchedOff(DefaultConnections.RABBITMQ_ENABLED);
        }
        String vhost = environment.getProperty("spring.rabbitmq.virtual-host", "/");
        return new NamedRow(NamedConnections.DEFAULT, environment.getProperty("spring.rabbitmq.host", "localhost") + ":"
                + environment.getProperty("spring.rabbitmq.port", "5672") + (vhost.startsWith("/") ? vhost : "/" + vhost),
                environment.getProperty("spring.rabbitmq.username", "guest"), tlsLabel(deploymentTls("omb.rabbitmq.tls")),
                true);
    }

    /** The IBM MQ queue manager of the deployment settings (omb.ibmmq.*), shown read-only. */
    private NamedRow defaultIbmMq() {
        if (!DefaultConnections.of(environment).ibmMq()) {
            return switchedOff(DefaultConnections.IBMMQ_ENABLED);
        }
        return new NamedRow(NamedConnections.DEFAULT, environment.getProperty("omb.ibmmq.queue-manager", "–") + " at "
                + environment.getProperty("omb.ibmmq.conn-name", "–"), environment.getProperty("omb.ibmmq.user", ""),
                tlsLabel(deploymentTls("omb.ibmmq.tls")), true);
    }

    /** A default connection that the deployment switched off. */
    private static NamedRow switchedOff(String property) {
        return new NamedRow(NamedConnections.DEFAULT, "switched off (" + property + "=false)", "", "–", true);
    }

    /** The TLS settings of a default connection from the deployment settings, or null if there are none or they are invalid. */
    private TlsSettings deploymentTls(String prefix) {
        try {
            return Binder.get(environment).bind(prefix, TlsSettings.class).orElse(null);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** How a connection uses TLS, for the connection lists. */
    static String tlsLabel(TlsSettings tls) {
        if (tls == null) {
            return "off";
        }
        if (!TlsSettings.on(tls)) {
            return "off (settings kept)";
        }
        return (tls.mutual() ? "mutual TLS" : "TLS")
                + (Boolean.FALSE.equals(tls.verifyHostname()) ? ", no host name check" : "");
    }

    private static Map<String, String> fields(Map<String, String> params, String prefix) {
        Map<String, String> fields = new LinkedHashMap<>();
        params.forEach((name, value) -> {
            if (name.startsWith(prefix)) {
                fields.put(name.substring(prefix.length()), value);
            }
        });
        return fields;
    }

    private static List<String> errorsWith(String first, List<String> errors) {
        List<String> all = new ArrayList<>();
        all.add(first);
        all.addAll(errors);
        return all;
    }

    static List<DiffLine> diff(String unified) {
        if (unified == null || unified.isEmpty()) {
            return List.of();
        }
        return unified.lines().map(line -> new DiffLine(
                line.startsWith("+++") || line.startsWith("---") ? "file"
                        : line.startsWith("@@") ? "hunk"
                        : line.startsWith("+") ? "add"
                        : line.startsWith("-") ? "del" : "ctx", line)).toList();
    }
}
