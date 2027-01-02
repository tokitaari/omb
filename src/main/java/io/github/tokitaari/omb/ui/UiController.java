package io.github.tokitaari.omb.ui;

import java.security.Principal;
import java.util.List;

import io.github.tokitaari.omb.deadletter.DeadLetter;
import io.github.tokitaari.omb.deadletter.DeadLetterNotFoundException;
import io.github.tokitaari.omb.deadletter.DeadLetterService;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.oauth2.client.registration.ClientRegistration;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/** Pages of the web UI. Every change is written to the audit log, also when it fails. */
@Controller
public class UiController {

    /** Dead letters shown per page; the oldest come first. */
    static final int DEAD_LETTER_PAGE_SIZE = 100;
    static final int AUDIT_PAGE_SIZE = 200;

    private final RouteOverview overview;
    private final RouteControl routeControl;
    private final DeadLetterService deadLetters;
    private final AuditLog auditLog;
    private final ObjectProvider<ClientRegistrationRepository> oidc;
    private final boolean hideDeadLetterContent;

    public UiController(RouteOverview overview, RouteControl routeControl, DeadLetterService deadLetters,
            AuditLog auditLog, ObjectProvider<ClientRegistrationRepository> oidc, UiProperties properties) {
        this.hideDeadLetterContent = properties.hideDeadLetterContent();
        this.overview = overview;
        this.routeControl = routeControl;
        this.deadLetters = deadLetters;
        this.auditLog = auditLog;
        this.oidc = oidc;
    }

    @GetMapping("/login")
    String login(@org.springframework.web.bind.annotation.RequestParam(required = false) String locked, Model model) {
        // Only a number: the page must not echo text from the address bar.
        if (locked != null && locked.matches("[0-9]{1,4}")) {
            model.addAttribute("lockedMinutes", Integer.parseInt(locked));
        }
        List<ClientRegistration> providers = new java.util.ArrayList<>();
        if (oidc.getIfAvailable() instanceof Iterable<?> registrations) {
            registrations.forEach(r -> providers.add((ClientRegistration) r));
        }
        model.addAttribute("providers", providers);
        return "login";
    }

    @GetMapping("/")
    String index(Model model) {
        addOverview(model);
        return "index";
    }

    /** Refreshed by the overview page every few seconds. */
    @GetMapping("/fragments/overview")
    String overviewFragment(Model model) {
        addOverview(model);
        return "index :: overview";
    }

    @PostMapping("/routes/{routeId}/stop")
    String stop(@PathVariable String routeId, Principal user, RedirectAttributes flash) {
        return change(user, "route.stop", routeId, null, flash, "/",
                () -> routeControl.stop(routeId, user.getName()), "Route " + routeId + " stopped.");
    }

    @PostMapping("/routes/{routeId}/start")
    String start(@PathVariable String routeId, Principal user, RedirectAttributes flash) {
        return change(user, "route.start", routeId, null, flash, "/",
                () -> routeControl.start(routeId, user.getName()), "Route " + routeId + " started.");
    }

    @GetMapping("/routes/{routeId}/dead-letters")
    String deadLetters(@PathVariable String routeId, Model model, Principal user) {
        if (!deadLetters.hasDeadLetters(routeId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "route has no dead-letter endpoint");
        }
        model.addAttribute("routeId", routeId);
        model.addAttribute("route", overview.routes().stream().filter(r -> r.id().equals(routeId)).findFirst()
                .orElseThrow());
        List<io.github.tokitaari.omb.deadletter.DeadLetter> shown = deadLetters.list(routeId, DEAD_LETTER_PAGE_SIZE);
        model.addAttribute("deadLetters", shown);
        model.addAttribute("hideContent", hideDeadLetterContent);
        // Dead letters can contain personal data. Thus the audit log records who looked at them, as for a change.
        auditLog.record(user.getName(), "dead-letter.view", routeId, null, true,
                shown.size() + (shown.size() == 1 ? " dead letter shown" : " dead letters shown")
                        + (hideDeadLetterContent ? ", content hidden" : ""));
        model.addAttribute("pageSize", DEAD_LETTER_PAGE_SIZE);
        model.addAttribute("resendable", deadLetters.canResend(routeId));
        model.addAttribute("sharedWith", deadLetters.sharedWith(routeId));
        model.addAttribute("unassigned", deadLetters.sharedWith(routeId).isEmpty() ? 0 : deadLetters.unassigned(routeId));
        java.time.Duration retention = deadLetters.retention(routeId);
        model.addAttribute("retention", retention);
        model.addAttribute("retentionText", retention == null ? null
                : io.github.tokitaari.omb.config.ConfigCodec.duration(retention));
        return "dead-letters";
    }

    /**
     * The original bytes of a dead letter as a file. The id is a parameter, because the name of a file can
     * have a percent sign or a semicolon. Spring Security refuses a path with these. The content can be confidential, so
     * the audit log records each download.
     */
    @GetMapping("/routes/{routeId}/dead-letters/content")
    ResponseEntity<byte[]> download(@PathVariable String routeId, @RequestParam String id, Principal user) {
        if (!deadLetters.hasDeadLetters(routeId)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "route has no dead-letter endpoint");
        }
        if (hideDeadLetterContent) {
            // A download shows the content that the page hides.
            auditLog.record(user.getName(), "dead-letter.download", routeId, id, false,
                    "content hidden (omb.ui.hide-dead-letter-content)");
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, "dead-letter content is hidden");
        }
        DeadLetter deadLetter;
        try {
            deadLetter = deadLetters.find(routeId, id);
        } catch (DeadLetterNotFoundException e) {
            auditLog.record(user.getName(), "dead-letter.download", routeId, id, false, e.getMessage());
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage());
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage());
        }
        auditLog.record(user.getName(), "dead-letter.download", routeId, id, true, deadLetter.body().length + " bytes");
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_OCTET_STREAM)
                .header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.attachment()
                        .filename(deadLetter.downloadName()).build().toString())
                .header("X-Content-Type-Options", "nosniff")
                .cacheControl(CacheControl.noStore())
                .body(deadLetter.body());
    }

    @PostMapping("/routes/{routeId}/dead-letters/resend")
    String resend(@PathVariable String routeId, @RequestParam String id, Principal user, RedirectAttributes flash) {
        return change(user, "dead-letter.resend", routeId, id, flash, "/routes/" + routeId + "/dead-letters",
                () -> deadLetters.resend(routeId, id, user.getName()), "Dead letter " + id + " sent back to the source.");
    }

    @PostMapping("/routes/{routeId}/dead-letters/delete")
    String delete(@PathVariable String routeId, @RequestParam String id, Principal user, RedirectAttributes flash) {
        return change(user, "dead-letter.delete", routeId, id, flash, "/routes/" + routeId + "/dead-letters",
                () -> deadLetters.delete(routeId, id, user.getName()), "Dead letter " + id + " deleted.");
    }

    @GetMapping("/audit")
    String audit(Model model) {
        model.addAttribute("entries", auditLog.recent(AUDIT_PAGE_SIZE));
        model.addAttribute("pageSize", AUDIT_PAGE_SIZE);
        return "audit";
    }

    private void addOverview(Model model) {
        model.addAttribute("routes", overview.routes());
        model.addAttribute("connections", overview.connections());
        model.addAttribute("withoutHostnameCheck", overview.withoutHostnameCheck());
    }

    @FunctionalInterface
    private interface Change {
        void run() throws Exception;
    }

    private String change(Principal user, String action, String routeId, String target, RedirectAttributes flash,
            String back, Change change, String success) {
        try {
            change.run();
            auditLog.record(user.getName(), action, routeId, target, true, null);
            flash.addFlashAttribute("message", success);
        } catch (DeadLetterNotFoundException | IllegalArgumentException e) {
            auditLog.record(user.getName(), action, routeId, target, false, e.getMessage());
            flash.addFlashAttribute("error", e.getMessage());
        } catch (Exception e) {
            auditLog.record(user.getName(), action, routeId, target, false, String.valueOf(e.getMessage()));
            flash.addFlashAttribute("error", action + " failed: " + e.getMessage());
        }
        return "redirect:" + back;
    }
}
