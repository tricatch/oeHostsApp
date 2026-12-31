package tricatch.oehostsapp.ui;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FrameLogTest {

    @Test
    void keepsTheLatestMessagesOnly() {
        FrameLog log = new FrameLog();
        for (int i = 0; i < 10_000; i++) log.add("m" + i, i % 2 == 0);
        int kept = log.texts().size();
        assertTrue(kept <= FrameLog.MAX_FRAMES && kept >= FrameLog.MAX_FRAMES / 2, "kept " + kept);
        assertEquals(10_000, kept + log.dropped());
        assertEquals("m9999", log.texts().get(kept - 1));
        assertFalse(log.sent(kept - 1));
        assertTrue(log.sent(kept - 2));
    }

    @Test
    void limitsTheSizeButKeepsALargeLastMessage() {
        FrameLog log = new FrameLog();
        String big = "x".repeat((int) FrameLog.MAX_BYTES);
        log.add("small", true);
        log.add(big, false);
        assertEquals(java.util.List.of(big), log.texts());
        log.add("next", true);
        assertEquals(java.util.List.of("next"), log.texts());
        assertEquals(8, log.bytes());
        log.dropAll();
        assertEquals(0, log.bytes());
        assertEquals(3, log.dropped());
    }
}
