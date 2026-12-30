package tricatch.oehostsapp.proxy;

import tricatch.oehostsapp.Listeners;
import tricatch.oehostsapp.store.Settings;
import tricatch.oehostsapp.store.Store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.SocketException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Who may use the proxy service. It listens on every network interface, so instead of a binding
 * or a password the user decides per device: a client on this PC (loopback or one of this PC's own
 * addresses) is always let in; any other address is asked about once, on screen, by its IP
 * ({@link #setAsker}). The answer is saved in the data file ({@link #attach}) and holds for that
 * address until it is removed from the list ({@link #forget}, {@link #clear}). The User-Agent is
 * not used for the question (iOS sends none with CONNECT); once a device is listed, the model or OS
 * its later requests to the service name ({@link #seen}) is kept with it
 * as a hint for the list.
 * Refusing or removing a device also closes the connections it has open ({@link #setRevoker}):
 * an HTTPS tunnel is checked only by its CONNECT, so it would otherwise keep working.
 * Requests that arrive before the answer, and every request after a refusal, are refused.
 */
public final class ClientAccess {

    public enum Decision { ALLOWED, DENIED, PENDING }

    /** A device asking to connect. */
    public record Request(String ip) {}

    /**
     * A decision taken on screen, in the order the devices asked, with the model and OS its
     * requests named so far (either may be null).
     */
    public record Entry(String ip, boolean allowed, String model, String os) {
        public Entry(String ip, boolean allowed) {
            this(ip, allowed, null, null);
        }

        /** What to show next to the address: the model, else the OS, else null. */
        public String device() {
            return model != null ? model : os;
        }
    }

    private static final Logger log = LoggerFactory.getLogger(ClientAccess.class);
    private static final Listeners listeners = new Listeners();
    private static final Map<String, Entry> decided = new LinkedHashMap<>();
    private static final Set<String> pending = ConcurrentHashMap.newKeySet();
    /** How long {@link #own} is believed: this PC's addresses change (DHCP, another network). */
    private static final long OWN_NANOS = 5_000_000_000L;
    /** Addresses lately found to be this PC's own (or not), so the interfaces are not listed per request. */
    private static final Map<InetAddress, Own> own = new ConcurrentHashMap<>();
    private static volatile Consumer<Request> asker;
    private static volatile Consumer<String> revoker;
    /** Where the answers are kept; null (tests, before start) keeps them in memory only. */
    private static volatile Store store;

    private ClientAccess() {}

    /**
     * Uses {@code s} for the saved answers: replaces the ones in memory with those in its settings,
     * and saves there from now on. Null detaches (answers stay in memory only).
     */
    public static void attach(Store s) {
        store = s;
        if (s == null) return;
        List<Settings.Device> saved;
        synchronized (s) {
            saved = List.copyOf(s.data.settings.fwdproxy.devices);
        }
        synchronized (decided) {
            decided.clear();
            for (Settings.Device d : saved) decided.put(d.ip, new Entry(d.ip, d.allowed, d.model, d.os));
        }
        listeners.fire();
    }

    /** Who shows the question (the main window); called on the proxy's thread. */
    public static void setAsker(Consumer<Request> a) {
        asker = a;
    }

    /**
     * Who closes the open connections of an address that may no longer use the service (the proxy
     * service); called with the address when a device is refused, removed or the list is cleared.
     */
    public static void setRevoker(Consumer<String> r) {
        revoker = r;
    }

    private static void revoke(String ip) {
        Consumer<String> r = revoker;
        if (r != null) r.accept(ip);
    }

    /** Runs {@code r} whenever a decision is taken, removed or the list is cleared. */
    public static Listeners.Subscription onChange(Runnable r) {
        return listeners.add(r);
    }

    /**
     * Whether a request from {@code client} may go on. A first request from an unknown device asks
     * the user (once; later requests wait for that answer) and is refused meanwhile.
     */
    public static Decision check(InetAddress client) {
        if (client == null || isThisPc(client)) return Decision.ALLOWED;
        String ip = client.getHostAddress();
        synchronized (decided) {
            Entry e = decided.get(ip);
            if (e != null) return e.allowed() ? Decision.ALLOWED : Decision.DENIED;
        }
        if (pending.add(ip)) {
            Consumer<Request> a = asker;
            if (a != null) a.accept(new Request(ip));
        }
        return Decision.PENDING;
    }

    /** The user's answer for {@code ip}; saved. */
    public static void decide(Request r, boolean allow) {
        synchronized (decided) {
            Entry old = decided.get(r.ip());
            decided.put(r.ip(), old == null ? new Entry(r.ip(), allow) : new Entry(r.ip(), allow, old.model(), old.os()));
        }
        pending.remove(r.ip());
        if (!allow) revoke(r.ip());
        persist();
        listeners.fire();
    }

    /**
     * A request of the listed device {@code ip} with these headers (either may be null): keeps the
     * model and OS it names, if they are new. Once a model is known nothing more is looked at; an
     * OS is replaced only by the same one with its version. Unlisted addresses are ignored.
     */
    public static void seen(String ip, String userAgent, String chModel) {
        if (ip == null || (userAgent == null && chModel == null)) return;
        synchronized (decided) {
            Entry e = decided.get(ip);
            if (e == null || e.model() != null) return;
            DeviceName.Info info = DeviceName.of(userAgent, chModel);
            String model = info.model();
            String os = better(e.os(), info.os());
            if (model == null && java.util.Objects.equals(os, e.os())) return;
            decided.put(ip, new Entry(ip, e.allowed(), model, os));
        }
        persist();
        listeners.fire();
    }

    /** {@code now} when {@code before} is unknown, or is the same OS without the version {@code now} has. */
    private static String better(String before, String now) {
        if (before == null) return now;
        if (now != null && now.startsWith(before + " ")) return now;
        return before;
    }

    /** The decisions taken so far, oldest first. */
    public static List<Entry> decisions() {
        synchronized (decided) {
            return List.copyOf(decided.values());
        }
    }

    /** Removes the answer for {@code ip}: that device is asked again on its next request. */
    public static void forget(String ip) {
        synchronized (decided) {
            decided.remove(ip);
        }
        pending.remove(ip);
        revoke(ip);
        persist();
        listeners.fire();
    }

    /** Forgets every decision: each device is asked again on its next request. */
    public static void clear() {
        List<String> ips;
        synchronized (decided) {
            ips = List.copyOf(decided.keySet());
            decided.clear();
        }
        for (String ip : ips) revoke(ip);
        pending.clear();
        own.clear();
        persist();
        listeners.fire();
    }

    /** Writes the answers to the data file; a failed save is logged and the answers stay in memory. */
    private static void persist() {
        Store s = store;
        if (s == null) return;
        List<Settings.Device> list = new ArrayList<>();
        for (Entry e : decisions()) list.add(new Settings.Device(e.ip(), e.allowed(), e.model(), e.os()));
        try {
            synchronized (s) {
                s.data.settings.fwdproxy.devices = list;
                s.save();
            }
        } catch (Store.StoreException e) {
            log.warn("could not save the device answers: {}", e.getMessage());
        }
    }

    /** Loopback, or an address of one of this PC's network interfaces. */
    static boolean isThisPc(InetAddress a) {
        return isThisPc(a, System.nanoTime(), x -> {
            try {
                return NetworkInterface.getByInetAddress(x) != null;
            } catch (SocketException e) {
                return false;
            }
        });
    }

    /** Whether an address was this PC's own at {@code at} ({@link System#nanoTime}). */
    private record Own(boolean yes, long at) {}

    /** {@link #isThisPc(InetAddress)} at {@code now}, asking {@code lookup} when the last answer is too old. */
    static boolean isThisPc(InetAddress a, long now, java.util.function.Predicate<InetAddress> lookup) {
        if (a.isLoopbackAddress() || a.isAnyLocalAddress()) return true;
        return own.compute(a, (x, last) ->
                last != null && now - last.at() < OWN_NANOS ? last : new Own(lookup.test(x), now)).yes();
    }
}
