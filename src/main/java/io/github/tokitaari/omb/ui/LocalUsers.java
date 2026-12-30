package io.github.tokitaari.omb.ui;

import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * The local users: those of the configuration ({@code omb.ui.users}) and those that admins add in the
 * web UI (table OMB_USER). The web UI cannot change a user of the configuration. Such a user comes
 * first, and its login needs no database table. Capital and small letters in a user name are not
 * different.
 */
public class LocalUsers implements UserDetailsService {

    static final int MIN_PASSWORD = 12;
    /** bcrypt reads only 72 bytes. */
    static final int MAX_PASSWORD_BYTES = 72;

    private static final String COLUMNS = "SELECT username, password, role, blocked, stamp, changed_at, changed_by FROM OMB_USER";
    /** The user name as {@link #key} makes it. In a Turkish database, LOWER without the collation gives a different letter. */
    private static final String KEY = "LOWER(username COLLATE \"C\")";
    private static final RowMapper<Stored> ROW = (rs, row) -> new Stored(rs.getString("username"), rs.getString("password"),
            Role.valueOf(rs.getString("role")), rs.getBoolean("blocked"), rs.getString("stamp"),
            rs.getTimestamp("changed_at").toInstant(), rs.getString("changed_by"));

    /** A user in the table OMB_USER. */
    public record Stored(String username, String password, Role role, boolean blocked, String stamp, Instant changedAt,
            String changedBy) {

        @Override
        public String toString() {
            // Never print the password hash.
            return "Stored[" + username + ", " + role + "]";
        }
    }

    /**
     * A local user for the web UI, without the password hash.
     *
     * @param configured whether the user comes from the configuration, so the web UI cannot change it
     * @param hidden     whether a user of the configuration has the same name, so this user cannot log in
     */
    public record View(String username, Role role, boolean configured, boolean blocked, boolean hidden, Instant changedAt,
            String changedBy) {
    }

    private final Map<String, UiProperties.LocalUser> configured = new LinkedHashMap<>();
    private final JdbcTemplate jdbc;
    private final PasswordEncoder encoder;

    public LocalUsers(List<UiProperties.LocalUser> configured, JdbcTemplate jdbc, PasswordEncoder encoder) {
        configured.forEach(user -> this.configured.put(key(user.username()), user));
        this.jdbc = jdbc;
        this.encoder = encoder;
    }

    @Override
    public UserDetails loadUserByUsername(String username) {
        UiProperties.LocalUser user = configured.get(key(username));
        if (user != null) {
            return User.withUsername(user.username()).password(user.password())
                    .roles(user.roles().stream().map(Role::name).toArray(String[]::new)).build();
        }
        return find(username).map(WebUser::new).orElseThrow(() -> new UsernameNotFoundException("unknown user"));
    }

    /** Whether the session of this user is still good: nobody changed, blocked or deleted the user after the login. */
    boolean isCurrent(WebUser user) {
        return !configured.containsKey(key(user.getUsername()))
                && find(user.getUsername()).filter(stored -> stored.stamp().equals(user.stamp())).isPresent();
    }

    /** All local users: first those of the configuration, then those of the web UI by name. */
    public List<View> list() {
        List<View> all = new java.util.ArrayList<>();
        configured.values().forEach(user -> all.add(view(user)));
        jdbc.query(COLUMNS + " ORDER BY " + KEY, ROW).forEach(user -> all.add(view(user)));
        return all;
    }

    /** A local user as the login finds it. */
    public Optional<View> view(String username) {
        UiProperties.LocalUser user = configured.get(key(username));
        return user != null ? Optional.of(view(user)) : stored(username);
    }

    /** A user of the web UI. */
    public Optional<View> stored(String username) {
        return find(username).map(this::view);
    }

    /** Whether at least one local user exists. */
    public boolean isEmpty() {
        return configured.isEmpty() && Integer.valueOf(0).equals(jdbc.queryForObject("SELECT count(*) FROM OMB_USER", Integer.class));
    }

    /** Whether this is the password of the user. It does not log the user in. */
    public boolean passwordMatches(String username, String password) {
        return encoder.matches(password, loadUserByUsername(username).getPassword());
    }

    /** Adds a user of the web UI. */
    public void create(String username, String password, Role role, String admin) {
        if (username == null || !username.matches("[A-Za-z0-9._@-]{1,64}")) {
            throw new IllegalArgumentException("A user name has a maximum of 64 letters, digits and the characters . _ @ -");
        }
        if (configured.containsKey(key(username))) {
            throw new IllegalArgumentException("The configuration already has a user with the name " + username);
        }
        checkPassword(username, password);
        try {
            jdbc.update("INSERT INTO OMB_USER (username, password, role, blocked, stamp, changed_at, changed_by)"
                            + " VALUES (?, ?, ?, FALSE, ?, ?, ?)",
                    username, encoder.encode(password), role.name(), stamp(), now(), admin);
        } catch (DuplicateKeyException e) {
            throw new IllegalArgumentException("A user with the name " + username + " already exists");
        }
    }

    /** Gives a user of the web UI a different role. */
    public void changeRole(String username, Role role, String admin) {
        change(username, "role = ?", role.name(), admin);
    }

    /** Gives a user of the web UI a new password. */
    public void changePassword(String username, String password, String admin) {
        checkPassword(username, password);
        change(username, "password = ?", encoder.encode(password), admin);
    }

    /** Blocks a user of the web UI, or permits the login again. */
    public void block(String username, boolean blocked, String admin) {
        change(username, "blocked = ?", blocked, admin);
    }

    /** Deletes a user of the web UI. */
    public void delete(String username) {
        found(username, jdbc.update("DELETE FROM OMB_USER WHERE " + KEY + " = ?", key(username)));
    }

    /** The column comes only from the methods above, never from a request. */
    private void change(String username, String column, Object value, String admin) {
        found(username, jdbc.update("UPDATE OMB_USER SET " + column + ", stamp = ?, changed_at = ?, changed_by = ?"
                + " WHERE " + KEY + " = ?", value, stamp(), now(), admin, key(username)));
    }

    private static void found(String username, int rows) {
        if (rows == 0) {
            throw new IllegalArgumentException("The web UI has no user with the name " + username);
        }
    }

    private static void checkPassword(String username, String password) {
        if (password == null || password.length() < MIN_PASSWORD) {
            throw new IllegalArgumentException("The password must have a minimum of " + MIN_PASSWORD + " characters");
        }
        if (password.getBytes(StandardCharsets.UTF_8).length > MAX_PASSWORD_BYTES) {
            throw new IllegalArgumentException("The password must have a maximum of " + MAX_PASSWORD_BYTES + " bytes");
        }
        if (password.equalsIgnoreCase(username)) {
            throw new IllegalArgumentException("The password must be different from the user name");
        }
    }

    private Optional<Stored> find(String username) {
        return jdbc.query(COLUMNS + " WHERE " + KEY + " = ?", ROW, key(username)).stream().findFirst();
    }

    private View view(UiProperties.LocalUser user) {
        return new View(user.username(), java.util.Collections.max(user.roles()), true, false, false, null, null);
    }

    private View view(Stored user) {
        return new View(user.username(), user.role(), false, user.blocked(), configured.containsKey(key(user.username())),
                user.changedAt(), user.changedBy());
    }

    private static String key(String username) {
        return String.valueOf(username).toLowerCase(Locale.ROOT);
    }

    private static String stamp() {
        return UUID.randomUUID().toString();
    }

    private static Timestamp now() {
        return Timestamp.from(Instant.now());
    }
}
