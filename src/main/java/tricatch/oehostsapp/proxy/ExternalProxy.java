package tricatch.oehostsapp.proxy;

import tricatch.oehostsapp.net.Network;
import tricatch.oehostsapp.store.Settings;
import tricatch.oehostsapp.store.Store;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tricatch.oe.proxy.ReverseProxyServer;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.UnknownHostException;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The external proxy: another HTTP proxy (a company's, for one) both proxies of the app connect
 * through, for networks where it is the only way out. It applies to what the proxy service relays
 * ({@link #forHost}), to the SSL proxy's decrypted domains (the same) and to the vhosts' backends
 * ({@link #forBackend}).
 *
 * <p>Connected to directly all the same:
 * <ul>
 *   <li>this PC, private and link-local IP addresses, and names without a dot;</li>
 *   <li>the exception list: {@link HostList};</li>
 *   <li>a host whose address another setting gives: one in the selected oeHosts profiles, and every
 *   name while the development DNS is in force. Not for a vhost's backend, which uses neither.</li>
 * </ul>
 * Nothing is looked up in DNS to decide: behind such a proxy the PC often cannot resolve outside names,
 * and the proxy is given the name.
 *
 * <p>When the proxy cannot be reached or refuses, the request fails: it never falls back to a direct
 * connection. A proxy that asks for a login is not supported.
 */
public final class ExternalProxy {

    /** What is in force; {@code proxy} is unresolved, null when off. */
    public record Config(InetSocketAddress proxy, HostList direct) {}

    /** Why a typed proxy address cannot be used. */
    public enum Problem {
        /** Not {@code host:port}. */
        FORMAT,
        /** This app's own proxy: every connection would come back to it. */
        SELF
    }

    static final Config OFF = new Config(null, HostList.NONE);

    private static final Logger log = LoggerFactory.getLogger(ExternalProxy.class);
    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]([A-Za-z0-9_.-]*[A-Za-z0-9_])?");

    private static volatile Store store;

    /** {@link #effective} as of one store revision, in one object so the two are always read together. */
    private record Cached(Store store, long revision, Config config) {}

    private static volatile Cached cached;

    private ExternalProxy() {}

    /**
     * Takes the settings from {@code s}; called before the reverse proxy starts, so none of its
     * requests goes out without asking, and whenever the proxy service starts.
     */
    static void attach(Store s) {
        store = s;
        cached = null;
        ReverseProxyServer.setUpstreamProxyResolver(s == null ? null : (host, port) -> forBackend(host));
    }

    /** The settings in force: {@link #OFF} while the switch is off or the address cannot be used. */
    public static Config effective() {
        Store s = store;
        if (s == null) return OFF;
        Cached c = cached;
        if (c != null && c.store() == s && c.revision() == s.revision()) return c.config();
        long rev;
        boolean on;
        String server, bypass;
        int servicePort;
        synchronized (s) {
            rev = s.revision();
            Settings.ExternalProxy e = s.data.settings.externalProxy;
            on = e.enabled;
            server = e.server;
            bypass = e.bypass;
            servicePort = s.data.settings.fwdproxy.port;
        }
        Config now = OFF;
        if (on) {
            Problem p = problem(server, servicePort);
            // The screen does not store such an address; a hand-edited file or a port changed since can.
            if (p != null) log.warn("external proxy: the stored address cannot be used ({}); connecting directly", p);
            else now = new Config(parseServer(server), HostList.parse(bypass));
        }
        cached = new Cached(s, rev, now);
        return now;
    }

    /**
     * Puts saved settings in force. When they differ from {@code before} the proxy service restarts,
     * since an open connection keeps the way it was made; oe-proxy asks for every request by itself.
     * Blocks for the restart: not on the event thread.
     */
    public static void apply(Config before) {
        Config now = effective();
        if (now.equals(before)) return;
        log.info("external proxy: {}; restarting the proxy service to close the open connections",
                now.proxy() == null ? "off" : describe(now.proxy()));
        ForwardProxy.restart();
    }

    /** The proxy the proxy service (or a decrypted domain's route) reaches {@code host} through, or null: directly. */
    static InetSocketAddress forHost(String host) {
        Config c = effective();
        if (c.proxy() == null || isDirect(c, host)) return null;
        if (ForwardProxy.hostsIp(host) != null) return null;
        if (DevDns.effective() != null && DevDns.isAsked(host)) return null;
        return c.proxy();
    }

    /** The proxy a vhost's backend is reached through, or null: directly. */
    static InetSocketAddress forBackend(String host) {
        Config c = effective();
        return c.proxy() == null || isDirect(c, host) ? null : c.proxy();
    }

    private static boolean isDirect(Config c, String host) {
        String h = HostList.normalize(host);
        InetAddress ip = HostList.literal(h);
        if (ip != null ? isLocal(ip) : h.indexOf('.') < 0 || h.endsWith(".localhost")) return true;
        return c.direct().matches(h);
    }

    private static boolean isLocal(InetAddress a) {
        if (a.isLoopbackAddress() || a.isAnyLocalAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()) return true;
        if (a instanceof Inet6Address) return (a.getAddress()[0] & 0xfe) == 0xfc; // unique local, fc00::/7
        return Network.isOwnAddress(a.getHostAddress());
    }

    // ── What is typed ───────────────────────────────────────────

    /**
     * Why {@code server} cannot be used while the proxy service has port {@code servicePort}, or null.
     * Looks nothing up, so another name of this PC passes: {@link #leadsHere} finds that.
     */
    public static Problem problem(String server, int servicePort) {
        InetSocketAddress a = parseServer(server);
        if (a == null) return Problem.FORMAT;
        if (!isOwnPort(a, servicePort)) return null;
        String h = a.getHostString().toLowerCase(Locale.ROOT);
        InetAddress ip = HostList.literal(h);
        boolean own = h.equals("localhost") || h.endsWith(".localhost")
                || ip != null && Network.isOwn(ip);
        return own ? Problem.SELF : null;
    }

    /**
     * Whether {@code server} is this app's own proxy under a name of this PC. Another proxy on this PC,
     * on a port of its own, is not. May look the name up: not on the event thread.
     */
    public static boolean leadsHere(String server, int servicePort) {
        InetSocketAddress a = parseServer(server);
        if (a == null || !isOwnPort(a, servicePort)) return false;
        try {
            for (InetAddress ip : InetAddress.getAllByName(a.getHostString())) if (Network.isOwn(ip)) return true;
        } catch (UnknownHostException e) {
            // not known here (now): not a name of this PC
        }
        return false;
    }

    private static boolean isOwnPort(InetSocketAddress a, int servicePort) {
        return a.getPort() == servicePort || a.getPort() == ReverseProxyServer.getConfig().getHttps().getPort();
    }

    /**
     * {@code host:port} or {@code [IPv6]:port} as an unresolved address, or null when it is neither.
     * The port has to be there (proxies have no usual one); a pasted {@code http://} and a slash at
     * the end are dropped.
     */
    public static InetSocketAddress parseServer(String text) {
        if (text == null) return null;
        String t = text.strip();
        if (t.regionMatches(true, 0, "http://", 0, 7)) t = t.substring(7);
        if (t.endsWith("/")) t = t.substring(0, t.length() - 1);
        int colon = t.lastIndexOf(':');
        if (colon <= 0 || !t.substring(colon + 1).matches("\\d{1,5}")) return null;
        int port = Integer.parseInt(t.substring(colon + 1));
        if (port < 1 || port > 65535) return null;
        String host = t.substring(0, colon);
        if (host.startsWith("[") && host.endsWith("]")) {
            host = host.substring(1, host.length() - 1);
            if (host.indexOf(':') < 0 || HostList.literal(host) == null) return null;
        } else if (IPV4.matcher(host).matches()) {
            if (HostList.literal(host) == null) return null;
        } else if (host.length() > 253 || !NAME.matcher(host).matches() || host.contains("..") || host.matches("(.*\\.)?\\d+")) {
            // The last: a short form of an IP address (127.1), which is no name.
            return null;
        }
        return InetSocketAddress.createUnresolved(host, port);
    }

    /** {@code host:port} as it is typed. */
    public static String describe(InetSocketAddress a) {
        String h = a.getHostString();
        return (h.indexOf(':') >= 0 ? "[" + h + "]" : h) + ":" + a.getPort();
    }
}
