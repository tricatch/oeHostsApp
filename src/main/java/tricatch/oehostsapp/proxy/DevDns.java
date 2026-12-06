package tricatch.oehostsapp.proxy;

import tricatch.oehostsapp.store.LauncherOptions;
import tricatch.oehostsapp.store.Store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * The development DNS server: while the launcher's switch is on (and {@code --proxy-server}, and a
 * server address is set), the proxy service resolves every host the selected oeHosts profiles do
 * not list through this one server only, never through the system DNS. A name it does not know
 * fails (502 through the proxy service, for a decrypted domain too: {@code SslProxy.connect}), which is what
 * the switch is for: seeing what a site needs that the development DNS does not answer.
 *
 * <pre>
 * oeHosts profiles -> development DNS (only) -> fails
 * </pre>
 *
 * IP addresses and {@code localhost} names are never asked. Answers are kept for their TTL (1 s to
 * 5 min), failures for a few seconds. LittleProxy resolves on its event loop, so a server out of
 * reach (a VPN down) must not stall every request of the service:
 * <ul>
 *   <li>one lookup per name at a time: a second request for the same name waits for the first's answer;</li>
 *   <li>until the server has answered lately, one lookup probes it and the others wait for that
 *   probe, so a burst of new names (Chrome starting) waits for one timeout, not one each;</li>
 *   <li>a server that did not answer is not asked again for a few seconds.</li>
 * </ul>
 */
public final class DevDns {

    private static final Logger log = LoggerFactory.getLogger(DevDns.class);
    public static final int DEFAULT_PORT = 53;
    static final int TIMEOUT_MS = 1500;
    static final int ATTEMPTS = 2;
    private static final long MIN_TTL_S = 1, MAX_TTL_S = 300;
    private static final long FAILURE_TTL_MS = 5_000;
    private static final long DOWN_MS = 5_000;
    /** How long an answer (any answer, "not found" too) shows the server is reachable. */
    private static final long UP_MS = 30_000;
    /** Longest wait for another thread's lookup: a lookup asks at most a few questions. */
    private static final long WAIT_MS = 4L * ATTEMPTS * TIMEOUT_MS + 1_000;
    private static final int MAX_CACHE = 2048;
    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");

    private static volatile Store store;
    /** {@link #effective} as of store revision {@link #revision}. */
    private static volatile InetSocketAddress server;
    private static volatile long revision = -1;
    private static final Map<String, Cached> cache = new ConcurrentHashMap<>();
    private static volatile long downUntil;
    private static volatile String downReason;
    private static volatile long upUntil;
    /** Lookups under way, by name: later requests for the same name wait for them. */
    private static final Map<String, CompletableFuture<Cached>> inflight = new ConcurrentHashMap<>();
    /** The lookup probing a server not known to answer; completes with whether it answered. Guarded by the class. */
    private static CompletableFuture<Boolean> probe;

    private DevDns() {}

    private record Cached(InetAddress address, UnknownHostException failure, long until) {}

    /** Takes the launcher options from {@code s}; called whenever the proxy service starts. */
    static void attach(Store s) {
        store = s;
        revision = -1;
        clear();
    }

    /** The server in force, or null when the proxy service uses the system DNS. */
    public static InetSocketAddress effective() {
        Store s = store;
        if (s == null) return null;
        if (s.revision() == revision) return server;
        long rev;
        InetSocketAddress now;
        synchronized (s) {
            rev = s.revision();
            now = inForce(s.data.launcher);
        }
        server = now;
        revision = rev;
        return now;
    }

    /** The server {@code o} puts in force: the switch and {@code --proxy-server} on, a valid address. */
    public static InetSocketAddress inForce(LauncherOptions o) {
        return o.proxyServer && o.devDns ? parseServer(o.devDnsServer) : null;
    }

    /**
     * Puts saved launcher options in force. When the server in force differs from {@code before}
     * the answers kept so far are dropped and the proxy service restarts, since an open connection
     * keeps the address it was made to. Blocks for the restart: not on the event thread.
     */
    public static void apply(InetSocketAddress before) {
        InetSocketAddress now = effective();
        if (Objects.equals(before, now)) return;
        clear();
        log.info("development DNS: {}; restarting the proxy service to close the open connections",
                now == null ? "off" : DnsQuery.describe(now));
        ForwardProxy.restart();
    }

    /**
     * The address to connect to for {@code host}, from the development DNS; null when it is not in
     * use or {@code host} is not asked (an IP address, a localhost name).
     *
     * @throws UnknownHostException when the server does not know the name or did not answer
     */
    public static InetAddress resolve(String host) throws UnknownHostException {
        InetSocketAddress srv = effective();
        if (srv == null || host == null || !isAsked(host)) return null;
        String key = DnsQuery.canonical(host);
        if (!DnsQuery.isValidName(key)) throw new DnsQuery.NotFound(host + ": not a host name");
        Cached c = cache.get(key);
        if (c == null || c.until <= System.currentTimeMillis()) {
            CompletableFuture<Cached> mine = new CompletableFuture<>();
            CompletableFuture<Cached> running = inflight.putIfAbsent(key, mine);
            if (running != null) {
                c = await(running, key);
            } else {
                try {
                    c = lookup(srv, key);
                } finally {
                    inflight.remove(key, mine);
                    mine.complete(c != null ? c : new Cached(null, new UnknownHostException(key + ": lookup failed"), 0));
                }
            }
        }
        if (c.failure != null) throw c.failure;
        return named(host, c.address);
    }

    /** Asks {@code srv} for {@code key}; the answer or the failure, never thrown. */
    private static Cached lookup(InetSocketAddress srv, String key) {
        if (downUntil > System.currentTimeMillis()) return down(key);
        CompletableFuture<Boolean> myProbe = null, otherProbe = null;
        if (upUntil <= System.currentTimeMillis()) {
            synchronized (DevDns.class) {
                if (probe == null) probe = myProbe = new CompletableFuture<>();
                else otherProbe = probe;
            }
        }
        if (otherProbe != null && !await(otherProbe)) return down(key);
        boolean answered = false;
        try {
            DnsQuery.Answer a = new DnsQuery(srv, TIMEOUT_MS, ATTEMPTS).lookup(key);
            answered = true;
            InetAddress first = a.addresses().get(0);
            long ttl = Math.max(MIN_TTL_S, Math.min(MAX_TTL_S, a.ttlSeconds()));
            log.info("development DNS: {} -> {}", key, first.getHostAddress());
            return put(key, new Cached(first, null, System.currentTimeMillis() + ttl * 1000));
        } catch (DnsQuery.Failed e) {
            log.warn("development DNS: {}", e.getMessage());
            if (e.noAnswer) {
                downReason = e.getMessage();
                downUntil = System.currentTimeMillis() + DOWN_MS;
                return new Cached(null, e, 0);
            }
            answered = true;
            return put(key, new Cached(null, e, System.currentTimeMillis() + FAILURE_TTL_MS));
        } catch (UnknownHostException e) {
            answered = true;
            log.info("development DNS: {}", e.getMessage());
            return put(key, new Cached(null, e, System.currentTimeMillis() + FAILURE_TTL_MS));
        } finally {
            if (answered) upUntil = System.currentTimeMillis() + UP_MS;
            if (myProbe != null) {
                synchronized (DevDns.class) {
                    probe = null;
                }
                myProbe.complete(answered);
            }
        }
    }

    /** The failure while the server is taken as out of reach; not kept per name. */
    private static Cached down(String key) {
        return new Cached(null, new UnknownHostException(key + ": " + downReason), 0);
    }

    private static Cached await(CompletableFuture<Cached> f, String key) {
        try {
            return f.get(WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return new Cached(null, new UnknownHostException(key + ": the development DNS lookup did not finish"), 0);
        }
    }

    private static boolean await(CompletableFuture<Boolean> probe) {
        try {
            return probe.get(WAIT_MS, TimeUnit.MILLISECONDS);
        } catch (Exception e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            return false;
        }
    }

    /** Whether {@code host} goes to the development DNS: not an IP address, not a localhost name. */
    static boolean isAsked(String host) {
        String h = DnsQuery.canonical(host);
        if (h.isEmpty() || h.startsWith("[") || h.indexOf(':') >= 0 || IPV4.matcher(h).matches()) return false;
        return !h.equals("localhost") && !h.endsWith(".localhost");
    }

    /**
     * {@code IP}, {@code IP:port}, a bare IPv6 address or {@code [IPv6]:port}; the port defaults to
     * 53. Only IP addresses (a server name would need a DNS of its own). Null when blank or invalid.
     */
    public static InetSocketAddress parseServer(String text) {
        if (text == null) return null;
        String t = text.strip();
        if (t.isEmpty()) return null;
        String ip = t;
        int port = DEFAULT_PORT;
        if (t.startsWith("[")) {
            int close = t.indexOf(']');
            if (close < 0) return null;
            ip = t.substring(1, close);
            String rest = t.substring(close + 1);
            if (!rest.isEmpty()) {
                if (!rest.startsWith(":")) return null;
                port = port(rest.substring(1));
            }
            if (ip.indexOf(':') < 0) return null;
        } else if (t.indexOf(':') == t.lastIndexOf(':') && t.indexOf(':') > 0) {
            ip = t.substring(0, t.indexOf(':'));
            port = port(t.substring(t.indexOf(':') + 1));
        }
        if (port < 1) return null;
        boolean v6 = ip.indexOf(':') >= 0;
        if (!v6 && !IPV4.matcher(ip).matches()) return null;
        if (!v6) {
            for (String part : ip.split("\\.")) if (Integer.parseInt(part) > 255) return null;
        } else if (!ip.matches("[0-9a-fA-F:.%A-Za-z]+")) {
            return null;
        }
        try {
            // A literal: getByName does not look anything up.
            return new InetSocketAddress(InetAddress.getByName(ip), port);
        } catch (UnknownHostException e) {
            return null;
        }
    }

    private static int port(String s) {
        if (!s.matches("\\d{1,5}")) return -1;
        int p = Integer.parseInt(s);
        return p >= 1 && p <= 65535 ? p : -1;
    }

    /** The address with the requested host name on it, so TLS (SNI) and the logs keep the name. */
    private static InetAddress named(String host, InetAddress a) throws UnknownHostException {
        return InetAddress.getByAddress(host.toLowerCase(Locale.ROOT), a.getAddress());
    }

    private static Cached put(String key, Cached c) {
        if (cache.size() >= MAX_CACHE) cache.clear();
        cache.put(key, c);
        return c;
    }

    private static void clear() {
        cache.clear();
        downUntil = 0;
        downReason = null;
        upUntil = 0;
    }
}
