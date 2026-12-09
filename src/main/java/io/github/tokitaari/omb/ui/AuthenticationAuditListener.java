package io.github.tokitaari.omb.ui;

import org.springframework.context.event.EventListener;
import org.springframework.http.HttpHeaders;
import org.springframework.security.authentication.event.AbstractAuthenticationFailureEvent;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * Writes logins and failed logins to the audit log. Scripts using HTTP Basic authenticate on
 * every request; for them only failures are recorded (the changes they make are recorded anyway).
 */
public class AuthenticationAuditListener {

    private final AuditLog auditLog;

    public AuthenticationAuditListener(AuditLog auditLog) {
        this.auditLog = auditLog;
    }

    @EventListener
    public void onSuccess(AuthenticationSuccessEvent event) {
        if (isHttpBasic()) {
            return;
        }
        auditLog.record(event.getAuthentication().getName(), "login", null, null, true,
                event.getAuthentication().getClass().getSimpleName());
    }

    @EventListener
    public void onFailure(AbstractAuthenticationFailureEvent event) {
        auditLog.record(String.valueOf(event.getAuthentication().getName()), "login", null, null, false,
                (isHttpBasic() ? "HTTP Basic: " : "") + event.getException().getMessage());
    }

    private static boolean isHttpBasic() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            String authorization = attributes.getRequest().getHeader(HttpHeaders.AUTHORIZATION);
            return authorization != null && authorization.regionMatches(true, 0, "Basic ", 0, 6);
        }
        return false;
    }
}
