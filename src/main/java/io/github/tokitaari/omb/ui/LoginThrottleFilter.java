package io.github.tokitaari.omb.ui;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Optional;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.http.HttpHeaders;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Stops logins that {@link LoginThrottle} locked before the password is checked: the login form
 * returns to {@code /login?locked}, HTTP Basic gets 429 with {@code Retry-After}.
 */
public class LoginThrottleFilter extends OncePerRequestFilter {

    private final LoginThrottle throttle;

    public LoginThrottleFilter(LoginThrottle throttle) {
        this.throttle = throttle;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        boolean form = "POST".equals(request.getMethod()) && "/login".equals(request.getServletPath());
        String username = form ? request.getParameter("username") : basicUser(request);
        if (username != null) {
            Optional<Duration> locked = throttle.locked(username, request.getRemoteAddr());
            if (locked.isPresent()) {
                long minutes = Math.max(1, (locked.get().toSeconds() + 59) / 60);
                if (form) {
                    response.sendRedirect(request.getContextPath() + "/login?locked=" + minutes);
                } else {
                    response.setHeader(HttpHeaders.RETRY_AFTER, String.valueOf(locked.get().toSeconds() + 1));
                    response.sendError(429, "Too many failed logins");
                }
                return;
            }
        }
        chain.doFilter(request, response);
    }

    private static String basicUser(HttpServletRequest request) {
        String header = request.getHeader(HttpHeaders.AUTHORIZATION);
        if (header == null || !header.regionMatches(true, 0, "Basic ", 0, 6)) {
            return null;
        }
        try {
            String decoded = new String(Base64.getDecoder().decode(header.substring(6).trim()), StandardCharsets.UTF_8);
            int colon = decoded.indexOf(':');
            return colon < 0 ? null : decoded.substring(0, colon);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
