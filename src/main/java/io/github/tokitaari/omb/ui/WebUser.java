package io.github.tokitaari.omb.ui;

import java.util.List;

import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.userdetails.User;

/** The principal of a local user from the web UI. The stamp shows whether the user changed after the login. */
public class WebUser extends User {

    private static final long serialVersionUID = 1L;

    private final String stamp;

    WebUser(LocalUsers.Stored user) {
        super(user.username(), user.password(), !user.blocked(), true, true, true,
                List.of(new SimpleGrantedAuthority(user.role().authority())));
        this.stamp = user.stamp();
    }

    String stamp() {
        return stamp;
    }
}
