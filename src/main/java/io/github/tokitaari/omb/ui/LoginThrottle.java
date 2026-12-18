package io.github.tokitaari.omb.ui;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Counts failed logins in memory (the bridge runs as one replica) and locks guessing. After
 * {@code max-failures}, it locks a user name for one client address. After
 * {@code max-address-failures}, it locks a client address that tries many user names. A lock for
 * each address prevents that a stranger locks out the real admin. The class forgets failures after
 * the lock duration.
 */
public class LoginThrottle {

    private final UiProperties.Login settings;
    private final Clock clock;
    private final Map<String, Deque<Instant>> failures = new ConcurrentHashMap<>();
    private final Map<String, Instant> lockedUntil = new ConcurrentHashMap<>();

    public LoginThrottle(UiProperties.Login settings, Clock clock) {
        this.settings = settings;
        this.clock = clock;
    }

    /** How long a lock stays. */
    public Duration lockDuration() {
        return settings.lockDuration();
    }

    /** How long the login stays locked, or empty if a login is allowed. */
    public Optional<Duration> locked(String username, String address) {
        Instant now = clock.instant();
        Duration longest = null;
        for (String key : new String[] {userKey(username, address), addressKey(address)}) {
            Instant until = lockedUntil.get(key);
            if (until == null) {
                continue;
            }
            if (!until.isAfter(now)) {
                lockedUntil.remove(key, until);
                continue;
            }
            Duration left = Duration.between(now, until);
            longest = longest == null || left.compareTo(longest) > 0 ? left : longest;
        }
        return Optional.ofNullable(longest);
    }

    /** Counts a failed login; true if this failure starts a lock. */
    public boolean failed(String username, String address) {
        Instant now = clock.instant();
        boolean userLock = count(userKey(username, address), settings.maxFailures(), now);
        boolean addressLock = count(addressKey(address), settings.maxAddressFailures(), now);
        return userLock || addressLock;
    }

    /** A successful login clears the failures of that user name from that address. */
    public void succeeded(String username, String address) {
        failures.remove(userKey(username, address));
    }

    private boolean count(String key, int max, Instant now) {
        if (failures.size() > MAX_TRACKED) {
            purge(now);
        }
        if (lockedUntil.containsKey(key) && lockedUntil.get(key).isAfter(now)) {
            return false;
        }
        Deque<Instant> times = failures.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (times) {
            Instant forgetBefore = now.minus(settings.lockDuration());
            while (!times.isEmpty() && times.peekFirst().isBefore(forgetBefore)) {
                times.pollFirst();
            }
            times.addLast(now);
            if (times.size() < max) {
                return false;
            }
            times.clear();
        }
        lockedUntil.put(key, now.plus(settings.lockDuration()));
        return true;
    }

    /** Drops what no longer matters, so guessing with ever new names cannot fill the memory. */
    private void purge(Instant now) {
        Instant forgetBefore = now.minus(settings.lockDuration());
        failures.entrySet().removeIf(e -> {
            synchronized (e.getValue()) {
                return e.getValue().isEmpty() || e.getValue().peekLast().isBefore(forgetBefore);
            }
        });
        lockedUntil.values().removeIf(until -> !until.isAfter(now));
    }

    private static final int MAX_TRACKED = 10_000;

    private static String userKey(String username, String address) {
        return "user:" + String.valueOf(username).toLowerCase(Locale.ROOT) + "@" + address;
    }

    private static String addressKey(String address) {
        return "address:" + address;
    }
}
