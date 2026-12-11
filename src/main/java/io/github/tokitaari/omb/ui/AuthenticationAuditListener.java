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
    private final LoginThrottle throttle;

    public AuthenticationAuditListener(AuditLog auditLog, LoginThrottle throttle) {
        this.auditLog = auditLog;
        this.throttle = throttle;
    }

    @EventListener
    public void onSuccess(AuthenticationSuccessEvent event) {
        throttle.succeeded(event.getAuthentication().getName(), clientAddress());
        if (isHttpBasic()) {
            return;
        }
        auditLog.record(event.getAuthentication().getName(), "login", null, null, true,
                event.getAuthentication().getClass().getSimpleName());
    }

    @EventListener
    public void onFailure(AbstractAuthenticationFailureEvent event) {
        String username = String.valueOf(event.getAuthentication().getName());
        String address = clientAddress();
        auditLog.record(username, "login", null, null, false,
                (isHttpBasic() ? "HTTP Basic: " : "") + event.getException().getMessage() + " (from " + address + ")");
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

    private static boolean isHttpBasic() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            String authorization = attributes.getRequest().getHeader(HttpHeaders.AUTHORIZATION);
            return authorization != null && authorization.regionMatches(true, 0, "Basic ", 0, 6);
        }
        return false;
    }
}
