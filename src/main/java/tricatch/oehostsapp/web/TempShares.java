package tricatch.oehostsapp.web;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/**
 * Temporary share URLs of oeHosts profiles ({@link ShareServer#TEMP_PATH}): at most one per
 * profile, valid for {@link #TTL} from its creation and never extended. A new one always gets a new
 * token, so a stopped or expired URL never works again. Kept in memory only: never saved, never in a
 * backup, gone when the app restarts. Independent of the profile's permanent sharing switch.
 */
public final class TempShares {

    /** How long a temporary URL works. Fixed: there is no extension and no choice of length. */
    public static final Duration TTL = Duration.ofMinutes(30);

    private static final String BASE32 = "0123456789abcdefghjkmnpqrstvwxyz";
    private static final SecureRandom RANDOM = new SecureRandom();

    /** A profile's temporary URL: its token and when it stops working. */
    public record Share(String itemId, String token, Instant expiresAt) {}

    private final Clock clock;
    private final Map<String, Share> byItem = new HashMap<>();
    private final Map<String, Share> byToken = new HashMap<>();

    public TempShares(Clock clock) {
        this.clock = clock;
    }

    /** A new temporary URL for {@code itemId}, replacing the one it had (which stops working at once). */
    public synchronized Share create(String itemId) {
        stop(itemId);
        Share s = new Share(itemId, newToken(), clock.instant().plus(TTL));
        byItem.put(itemId, s);
        byToken.put(s.token(), s);
        return s;
    }

    /** The working temporary URL of {@code itemId}, or null (none, stopped or expired). */
    public synchronized Share current(String itemId) {
        evictExpired();
        return byItem.get(itemId);
    }

    /** The profile id a working token names, or null. */
    public synchronized String itemIdFor(String token) {
        evictExpired();
        Share s = token == null ? null : byToken.get(token);
        return s == null ? null : s.itemId();
    }

    /** Stops {@code itemId}'s temporary URL now (nothing when it has none). */
    public synchronized void stop(String itemId) {
        Share s = byItem.remove(itemId);
        if (s != null) byToken.remove(s.token());
    }

    /** When the next working temporary URL runs out, or null when there is none. */
    public synchronized Instant nextExpiry() {
        evictExpired();
        Instant next = null;
        for (Share s : byItem.values()) if (next == null || s.expiresAt().isBefore(next)) next = s.expiresAt();
        return next;
    }

    /** How long {@code s} still works (zero once expired). */
    public Duration remaining(Share s) {
        Duration d = Duration.between(clock.instant(), s.expiresAt());
        return d.isNegative() ? Duration.ZERO : d;
    }

    /** {@code mm:ss} of {@link #remaining}. */
    public static String format(Duration d) {
        long sec = Math.max(0, d.toSeconds());
        return String.format("%02d:%02d", sec / 60, sec % 60);
    }

    private void evictExpired() {
        Instant now = clock.instant();
        for (Iterator<Share> it = byItem.values().iterator(); it.hasNext(); ) {
            Share s = it.next();
            if (!now.isBefore(s.expiresAt())) {
                it.remove();
                byToken.remove(s.token());
            }
        }
    }

    /** 80 random bits in 16 Crockford base32 digits (the alphabet of the item ids). */
    private static String newToken() {
        byte[] b = new byte[10];
        RANDOM.nextBytes(b);
        char[] out = new char[16];
        long hi = 0, lo = 0;
        for (int k = 0; k < 5; k++) hi = (hi << 8) | (b[k] & 0xff);
        for (int k = 5; k < 10; k++) lo = (lo << 8) | (b[k] & 0xff);
        for (int k = 7; k >= 0; k--, hi >>>= 5) out[k] = BASE32.charAt((int) (hi & 31));
        for (int k = 15; k >= 8; k--, lo >>>= 5) out[k] = BASE32.charAt((int) (lo & 31));
        return new String(out);
    }
}
