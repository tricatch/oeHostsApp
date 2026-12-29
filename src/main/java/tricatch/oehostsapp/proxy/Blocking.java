package tricatch.oehostsapp.proxy;

import tricatch.oehostsapp.store.Store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * The blocked hosts ({@link HostList}): the proxy service refuses their requests and tunnels with a
 * 403, to see how a page or an app copes without them. It needs no decryption, and only what passes
 * the proxy service is blocked.
 */
public final class Blocking {

    private static final Logger log = LoggerFactory.getLogger(Blocking.class);

    /** {@link #effective} as of one store revision, in one object so the two are always read together. */
    private record Cached(Store store, long revision, HostList hosts) {}

    private static volatile Store store;
    private static volatile Cached cached;

    private Blocking() {}

    /** Takes the settings from {@code s}; called whenever the proxy service starts. */
    static void attach(Store s) {
        store = s;
        cached = null;
    }

    /** The hosts blocked now: the stored list while the switch is on, else {@link HostList#NONE}. */
    public static HostList effective() {
        Store s = store;
        if (s == null) return HostList.NONE;
        Cached c = cached;
        if (c != null && c.store() == s && c.revision() == s.revision()) return c.hosts();
        long rev;
        boolean on;
        String text;
        synchronized (s) {
            rev = s.revision();
            on = s.data.settings.blocking.enabled;
            text = s.data.settings.blocking.hosts;
        }
        HostList now = on ? HostList.parse(text) : HostList.NONE;
        if (now.isEmpty()) now = HostList.NONE;
        cached = new Cached(s, rev, now);
        return now;
    }

    /**
     * Puts saved settings in force. When they differ from {@code before} the proxy service restarts:
     * a tunnel that is open passes bytes without another request to check. Blocks for the restart:
     * not on the event thread.
     */
    public static void apply(HostList before) {
        HostList now = effective();
        if (now.equals(before)) return;
        log.info("blocked hosts: {}; restarting the proxy service to close the open tunnels", now.isEmpty() ? "none" : "changed");
        ForwardProxy.restart();
    }

    /** The host of a Network row ({@code host} or {@code host:port}) as the list has it. */
    public static String name(String host) {
        return HostList.normalize(ForwardProxy.HostPort.parse(host, 443).host());
    }
}
