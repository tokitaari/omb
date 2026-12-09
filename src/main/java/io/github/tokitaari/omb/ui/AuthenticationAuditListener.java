package io.github.tokitaari.omb.ui;

import org.springframework.context.event.EventListener;
import org.springframework.security.authentication.event.AbstractAuthenticationFailureEvent;
import org.springframework.security.authentication.event.AuthenticationSuccessEvent;

/** Writes successful and failed logins to the audit log. */
public class AuthenticationAuditListener {

    private final AuditLog auditLog;

    public AuthenticationAuditListener(AuditLog auditLog) {
        this.auditLog = auditLog;
    }

    @EventListener
    public void onSuccess(AuthenticationSuccessEvent event) {
        auditLog.record(event.getAuthentication().getName(), "login", null, null, true,
                event.getAuthentication().getClass().getSimpleName());
    }

    @EventListener
    public void onFailure(AbstractAuthenticationFailureEvent event) {
        auditLog.record(String.valueOf(event.getAuthentication().getName()), "login", null, null, false,
                event.getException().getMessage());
    }
}
