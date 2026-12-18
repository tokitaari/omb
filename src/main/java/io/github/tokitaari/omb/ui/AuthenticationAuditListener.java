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
    private final LoginThrottle throttle;

    public AuthenticationAuditListener(AuditLog auditLog, LoginThrottle throttle) {
        this.auditLog = auditLog;
        this.throttle = throttle;
    }

    /** Records a successful login. */
    @EventListener
    public void onSuccess(AuthenticationSuccessEvent event) {
        String scheme = scheme();
        if (!"Bearer".equals(scheme)) {
            throttle.succeeded(event.getAuthentication().getName(), clientAddress());
        }
        if (scheme != null) {
            return;
        }
        auditLog.record(event.getAuthentication().getName(), "login", null, null, true,
                event.getAuthentication().getClass().getSimpleName());
    }

    /** Records a failed login and counts it for the login throttle. */
    @EventListener
    public void onFailure(AbstractAuthenticationFailureEvent event) {
        if (event instanceof AuthenticationFailureProviderNotFoundEvent) {
            // A provider manager without a provider for this kind of login. It gets the login after the right
            // manager refused it (and this refusal is recorded). Thus it is not a separate login attempt.
            return;
        }
        String scheme = scheme();
        String address = clientAddress();
        if ("Bearer".equals(scheme)) {
            // The principal of a refused bearer token is the token itself: never store it. Tokens are
            // not guessable, so they are not throttled like passwords.
            auditLog.record("bearer token", "login", null, null, false,
                    "Bearer token: " + safeReason(event) + " (from " + address + ")");
            return;
        }
        String username = String.valueOf(event.getAuthentication().getName());
        auditLog.record(username, "login", null, null, false,
                ("Basic".equals(scheme) ? "HTTP Basic: " : "") + event.getException().getMessage() + " (from " + address + ")");
        if (throttle.failed(username, address)) {
            auditLog.record(username, "login.locked", null, address, false,
                    "too many failed logins; locked for " + io.github.tokitaari.omb.config.ConfigCodec.duration(throttle.lockDuration()));
        }
    }

    private static String clientAddress() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            return attributes.getRequest().getRemoteAddr();
        }
        return "unknown";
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
