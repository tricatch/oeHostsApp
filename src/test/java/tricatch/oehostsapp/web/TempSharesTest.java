package tricatch.oehostsapp.web;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;

import static org.junit.jupiter.api.Assertions.*;

class TempSharesTest {

    /** A clock the test moves by hand. */
    private static final class Hand extends Clock {
        Instant now = Instant.parse("2026-11-30T10:00:00Z");

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void worksForThirtyMinutesThenIsGone() {
        Hand clock = new Hand();
        TempShares t = new TempShares(clock);
        assertNull(t.current("a"));
        assertNull(t.nextExpiry());

        TempShares.Share s = t.create("a");
        assertEquals(s, t.current("a"));
        assertEquals("a", t.itemIdFor(s.token()));
        assertEquals(clock.now.plus(Duration.ofMinutes(30)), s.expiresAt());
        assertEquals(s.expiresAt(), t.nextExpiry());
        assertEquals("30:00", TempShares.format(t.remaining(s)));

        // Reopening the dialog later shows the same URL and the time that is left, not a fresh 30 minutes.
        clock.now = clock.now.plus(Duration.ofMinutes(10).plusSeconds(18));
        assertEquals(s, t.current("a"));
        assertEquals("19:42", TempShares.format(t.remaining(s)));

        // At the end it stops working, and nothing brings it back.
        clock.now = s.expiresAt();
        assertNull(t.current("a"));
        assertNull(t.itemIdFor(s.token()));
        assertNull(t.nextExpiry());
        assertEquals("00:00", TempShares.format(t.remaining(s)));
    }

    @Test
    void aNewOneAlwaysHasANewTokenAndStopEndsItAtOnce() {
        Hand clock = new Hand();
        TempShares t = new TempShares(clock);
        TempShares.Share first = t.create("a");
        TempShares.Share b = t.create("b");
        TempShares.Share second = t.create("a");
        assertNotEquals(first.token(), second.token());
        assertNull(t.itemIdFor(first.token()));
        assertEquals("a", t.itemIdFor(second.token()));

        t.stop("a");
        assertNull(t.current("a"));
        assertNull(t.itemIdFor(second.token()));
        assertEquals("b", t.itemIdFor(b.token()));
        t.stop("a");

        TempShares.Share third = t.create("a");
        assertNotEquals(second.token(), third.token());
        assertNull(t.itemIdFor(null));
        assertNull(t.itemIdFor("unknown"));
    }

    @Test
    void nextExpiryIsTheEarliest() {
        Hand clock = new Hand();
        TempShares t = new TempShares(clock);
        TempShares.Share a = t.create("a");
        clock.now = clock.now.plusSeconds(60);
        t.create("b");
        assertEquals(a.expiresAt(), t.nextExpiry());
        t.stop("a");
        assertEquals(a.expiresAt().plusSeconds(60), t.nextExpiry());
    }
}
