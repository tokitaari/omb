package io.github.tokitaari.omb.ui;

import org.springframework.context.event.EventListener;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.event.AbstractAuthenticationFailureEvent;
import org.springframework.security.authentication.event.AuthenticationFailureProviderNotFoundEvent;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Writes logins and failed logins to the audit log. Scripts using HTTP Basic or bearer tokens
 * authenticate on every request; for them only failures are recorded (the changes they make are
 * recorded anyway). A refused bearer token is recorded as "bearer token", never with the token.
 */
public class AuthenticationAuditListener {

    private final AuditLog auditLog;

    public AuthenticationAuditListener(AuditLog auditLog) {
        this.auditLog = auditLog;
    }

    @EventListener
    public void onSuccess(AuthenticationSuccessEvent event) {
        if (scheme() != null) {
            return;
        }
        auditLog.record(event.getAuthentication().getName(), "login", null, null, true,
                event.getAuthentication().getClass().getSimpleName());
    }

    @EventListener
    public void onFailure(AbstractAuthenticationFailureEvent event) {
        if (event instanceof AuthenticationFailureProviderNotFoundEvent) {
            // A provider manager without a provider for this kind of login, asked after the right one has
            // already refused it (which is recorded): not a login attempt of its own.
            return;
        }
        String scheme = scheme();
        if ("Bearer".equals(scheme)) {
            // The principal of a refused bearer token is the token itself: never store it.
            auditLog.record("bearer token", "login", null, null, false, "Bearer token: " + safeReason(event));
            return;
        }
        auditLog.record(String.valueOf(event.getAuthentication().getName()), "login", null, null, false,
                ("Basic".equals(scheme) ? "HTTP Basic: " : "") + event.getException().getMessage());
    }

    /** The reason without any token text, which some JWT errors quote. */
    private static String safeReason(AbstractAuthenticationFailureEvent event) {
        String message = String.valueOf(event.getException().getMessage());
        Object token = event.getAuthentication().getPrincipal();
        if (token instanceof String text && !text.isEmpty()) {
            message = message.replace(text, "[token]");
        }
        return message.replaceAll("eyJ[A-Za-z0-9_-]*\\.[A-Za-z0-9_.-]*", "[token]");
    }

    /** "Basic" or "Bearer" for requests that authenticate with an Authorization header, otherwise null. */
    private static String scheme() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            String authorization = attributes.getRequest().getHeader(HttpHeaders.AUTHORIZATION);
            if (authorization != null && authorization.regionMatches(true, 0, "Basic ", 0, 6)) {
                return "Basic";
            }
            if (authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)) {
                return "Bearer";
            }
        }
        return null;
    }
}
