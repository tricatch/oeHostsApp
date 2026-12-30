package tricatch.oehostsapp.ui;

import java.util.ArrayList;
import java.util.List;

/**
 * The WebSocket messages of one Network row, the latest ones only: a connection can stay open for
 * days, so the oldest are dropped beyond {@link #MAX_FRAMES} messages or {@link #MAX_BYTES}. Only
 * touched on the event thread.
 */
final class FrameLog {

    static final int MAX_FRAMES = 2000;
    static final long MAX_BYTES = 2L * 1024 * 1024;

    private final List<String> texts = new ArrayList<>();
    /** For each of {@link #texts}: whether the client sent it (else the server). */
    private final List<Boolean> sent = new ArrayList<>();
    private long bytes;
    private int dropped;

    void add(String text, boolean fromClient) {
        texts.add(text);
        sent.add(fromClient);
        bytes += size(text);
        if (texts.size() <= MAX_FRAMES && bytes <= MAX_BYTES) return;
        // A quarter at once, so a busy connection does not shift the list for every message.
        int n = 0;
        while (n < texts.size() - 1 && (texts.size() - n > MAX_FRAMES * 3 / 4 || bytes > MAX_BYTES * 3 / 4)) {
            bytes -= size(texts.get(n++));
        }
        drop(n);
    }

    /** Drops every message (the tab's bodies take too much memory). */
    void dropAll() {
        drop(texts.size());
        bytes = 0;
    }

    private void drop(int n) {
        texts.subList(0, n).clear();
        sent.subList(0, n).clear();
        dropped += n;
    }

    private static long size(String text) {
        return text.length() * 2L;
    }

    /** The messages kept, oldest first; a view, not a copy. */
    List<String> texts() {
        return texts;
    }

    /** Whether the client sent message {@code i} of {@link #texts}. */
    boolean sent(int i) {
        return sent.get(i);
    }

    /** What the messages kept take in memory, roughly. */
    long bytes() {
        return bytes;
    }

    /** How many older messages were dropped. */
    int dropped() {
        return dropped;
    }
}
