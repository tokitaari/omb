package io.github.tokitaari.omb.ui;

import java.security.Principal;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.HttpStatus;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.stereotype.Controller;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

/**
 * The page "Users" for admins: local users, the last logins of external users, and the test of the user
 * access. The audit log records each change and each test, but never a password.
 */
@Controller
public class UsersController {

    /** External users shown on the page; the newest logins come first. */
    static final int EXTERNAL_PAGE_SIZE = 200;
    private static final int MAX_TEST_GROUPS = 500;

    /** An external user with the role that the current settings give. */
    public record ExternalUser(ExternalLogins.Login login, Role role) {
    }

    /** The settings for a bridge role. */
    public record Mapping(Role role, List<String> groups) {
    }

    /** One group of a test, with its bridge role or null. */
    public record TestedGroup(String name, Role role) {
    }

    /** The result of a test. It has no password. */
    public record TestResult(boolean ok, String text, Role role, List<TestedGroup> groups) {
    }

    private final LocalUsers users;
    private final ExternalLogins externalLogins;
    private final OidcRoleMapper roleMapper;
    private final AuditLog auditLog;
    private final TransactionTemplate transaction;
    private final boolean external;
    /** Limits the password tests of an admin. It is separate from the login, so a test never locks a user. */
    private final LoginThrottle testThrottle;

    public UsersController(LocalUsers users, ExternalLogins externalLogins, OidcRoleMapper roleMapper, AuditLog auditLog,
            PlatformTransactionManager transactions, ObjectProvider<ClientRegistrationRepository> oidc, ObjectProvider<JwtDecoder> tokens, UiProperties properties) {
        this.users = users;
        this.externalLogins = externalLogins;
        this.roleMapper = roleMapper;
        this.auditLog = auditLog;
        this.transaction = new TransactionTemplate(transactions);
        this.external = oidc.getIfAvailable() != null || tokens.getIfAvailable() != null;
        this.testThrottle = new LoginThrottle(properties.login(), Clock.systemUTC());
    }

    @GetMapping("/users")
    String page(Model model, Principal admin) {
        model.addAttribute("users", users.list());
        model.addAttribute("roles", Role.values());
        model.addAttribute("minPassword", LocalUsers.MIN_PASSWORD);
        model.addAttribute("external", external);
        List<ExternalUser> logins = externalLogins.recent(EXTERNAL_PAGE_SIZE).stream()
                .map(login -> new ExternalUser(login, roleMapper.role(login.groups()))).toList();
        model.addAttribute("logins", logins);
        model.addAttribute("claims", roleMapper.claims());
        model.addAttribute("mappings", java.util.Arrays.stream(Role.values())
                .map(role -> new Mapping(role, roleMapper.configured(role))).toList());
        return "users";
    }

    @GetMapping("/users/edit")
    String edit(@RequestParam String username, Model model, Principal admin) {
        LocalUsers.View user = users.stored(username)
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "no such user in the web UI"));
        model.addAttribute("user", user);
        model.addAttribute("self", isSelf(user.username(), admin));
        model.addAttribute("roles", Role.values());
        model.addAttribute("minPassword", LocalUsers.MIN_PASSWORD);
        return "user-edit";
    }

    @PostMapping("/users/create")
    String create(@RequestParam String username, @RequestParam String password, @RequestParam Role role, Principal admin,
            RedirectAttributes flash) {
        String name = username.trim();
        return change(admin, "user.create", name, "role " + text(role), flash, "/users",
                () -> users.create(name, password, role, admin.getName()), "User " + name + " added.");
    }

    @PostMapping("/users/role")
    String role(@RequestParam String username, @RequestParam Role role, Principal admin, RedirectAttributes flash) {
        return change(admin, "user.role", username, "role " + text(role), flash, "/users", () -> {
            refuseSelf(username, admin);
            users.changeRole(username, role, admin.getName());
        }, "User " + username + " has the role " + text(role) + " now.");
    }

    @PostMapping("/users/password")
    String password(@RequestParam String username, @RequestParam String password, Principal admin, RedirectAttributes flash) {
        return change(admin, "user.password", username, null, flash, "/users",
                () -> users.changePassword(username, password, admin.getName()), "User " + username + " has a new password.");
    }

    @PostMapping("/users/block")
    String block(@RequestParam String username, @RequestParam boolean blocked, Principal admin, RedirectAttributes flash) {
        return change(admin, blocked ? "user.block" : "user.unblock", username, null, flash, "/users", () -> {
            refuseSelf(username, admin);
            users.block(username, blocked, admin.getName());
        }, "User " + username + (blocked ? " is blocked." : " can log in again."));
    }

    @PostMapping("/users/delete")
    String delete(@RequestParam String username, Principal admin, RedirectAttributes flash) {
        return change(admin, "user.delete", username, null, flash, "/users", () -> {
            refuseSelf(username, admin);
            users.delete(username);
        }, "User " + username + " deleted.");
    }

    @PostMapping("/users/external/remove")
    String removeExternal(@RequestParam String provider, @RequestParam String subject, @RequestParam String username,
            Principal admin, RedirectAttributes flash) {
        return change(admin, "user.external-remove", username, provider, flash, "/users",
                () -> externalLogins.remove(provider, subject), "The last login of " + username + " is removed from the list.");
    }

    /** Tests a local user. Without a password, only the user and the role. */
    @PostMapping("/users/test")
    String test(@RequestParam String username, @RequestParam(defaultValue = "") String password, Principal admin,
            RedirectAttributes flash) {
        String name = username.trim();
        TestResult result = testLocal(name, password, admin.getName());
        auditLog.record(admin.getName(), "user.test", null, name, result.ok(), result.text());
        flash.addFlashAttribute("localTest", result);
        flash.addFlashAttribute("testedUser", name);
        return "redirect:/users#test";
    }

    /** Tests which bridge role a user with these groups of the identity provider gets. */
    @PostMapping("/users/test-groups")
    String testGroups(@RequestParam String groups, Principal admin, RedirectAttributes flash) {
        List<String> names = groups.lines().map(String::trim).filter(line -> !line.isEmpty()).distinct().toList();
        if (names.size() > MAX_TEST_GROUPS) {
            flash.addFlashAttribute("groupTest", failed("Enter a maximum of " + MAX_TEST_GROUPS + " groups. The test did not examine them."));
            return "redirect:/users#test";
        }
        Role role = roleMapper.role(names);
        String text = names.isEmpty() ? "Enter one group or more."
                : role == null ? "These groups give no role. The bridge refuses the user."
                : "A user with these groups gets the role " + text(role) + ".";
        flash.addFlashAttribute("groupTest", new TestResult(role != null, text, role,
                names.stream().map(name -> new TestedGroup(name, roleMapper.role(name))).toList()));
        flash.addFlashAttribute("testedGroups", String.join("\n", names));
        auditLog.record(admin.getName(), "user.test", null, null, role != null, "groups " + String.join(", ", names) + ": " + text);
        return "redirect:/users#test";
    }

    private TestResult testLocal(String username, String password, String admin) {
        Optional<LocalUsers.View> found = users.view(username);
        if (found.isEmpty()) {
            return failed("No local user has the name " + username + ".");
        }
        LocalUsers.View user = found.get();
        if (!password.isEmpty()) {
            Optional<Duration> locked = testThrottle.locked(user.username(), admin);
            if (locked.isPresent()) {
                return failed("Too many failed tests of this user. Try again in " + (locked.get().toMinutes() + 1) + " min.");
            }
            if (!users.passwordMatches(username, password)) {
                testThrottle.failed(user.username(), admin);
                return failed("The password of " + user.username() + " is wrong.");
            }
            testThrottle.succeeded(user.username(), admin);
        }
        if (user.blocked()) {
            return failed("The user " + user.username() + " is blocked and cannot log in.");
        }
        return new TestResult(true, password.isEmpty()
                ? "The user " + user.username() + " exists and has the role " + text(user.role()) + ". The password was not tested."
                : "The login of " + user.username() + " works. The role is " + text(user.role()) + ".", user.role(), List.of());
    }

    private static TestResult failed(String text) {
        return new TestResult(false, text, null, List.of());
    }

    /** Only a local user of the web UI can be "self". An external user with the same name is a different person. */
    private static boolean isSelf(String username, Principal admin) {
        return admin instanceof org.springframework.security.core.Authentication login
                && login.getPrincipal() instanceof WebUser user && user.getUsername().equalsIgnoreCase(username);
    }

    private static void refuseSelf(String username, Principal admin) {
        if (isSelf(username, admin)) {
            throw new IllegalArgumentException("You cannot change your own role, and you cannot block or delete yourself");
        }
    }

    private static String text(Role role) {
        return role.name().toLowerCase(Locale.ROOT);
    }

    private String change(Principal admin, String action, String username, String detail, RedirectAttributes flash, String back,
            Runnable change, String success) {
        try {
            // Together: a change without an entry in the audit log does not stay.
            transaction.executeWithoutResult(status -> {
                change.run();
                auditLog.record(admin.getName(), action, null, username, true, detail);
            });
            flash.addFlashAttribute("message", success);
        } catch (RuntimeException e) {
            auditLog.record(admin.getName(), action, null, username, false, e.getMessage());
            flash.addFlashAttribute("error", e instanceof IllegalArgumentException ? e.getMessage() + "."
                    : "The change of the user failed. Refer to the log of the bridge.");
            if (!(e instanceof IllegalArgumentException)) {
                LOG.error("The change of a user failed", e);
            }
        }
        return "redirect:" + back;
    }

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(UsersController.class);
}
