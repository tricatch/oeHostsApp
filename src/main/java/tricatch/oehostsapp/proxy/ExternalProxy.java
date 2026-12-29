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
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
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
 *   <li>the exception list: {@link SslRules}' lines, or an IP address on a line;</li>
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
    public record Config(InetSocketAddress proxy, SslRules names, Set<String> addresses) {}

    /** Why a typed proxy address cannot be used. */
    public enum Problem {
        /** Not {@code host:port}. */
        FORMAT,
        /** This app's own proxy: every connection would come back to it. */
        SELF
    }

    static final Config OFF = new Config(null, SslRules.NONE, Set.of());

    private static final Logger log = LoggerFactory.getLogger(ExternalProxy.class);
    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]([A-Za-z0-9_.-]*[A-Za-z0-9_])?");

    private static volatile Store store;

    /** {@link #effective} as of one store revision, in one object so the two are always read together. */
    private record Cached(Store store, long revision, Config config) {}

    private static volatile Cached cached;

    private ExternalProxy() {}

    /** Takes the settings from {@code s}; called whenever the proxy service starts. */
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
            else now = new Config(parseServer(server), SslRules.parse(bypass), addresses(bypass));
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
        String h = host.toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        if (h.endsWith(".")) h = h.substring(0, h.length() - 1);
        InetAddress ip = literal(h);
        if (ip != null) return isLocal(ip) || c.addresses().contains(ip.getHostAddress());
        if (h.indexOf('.') < 0 || h.endsWith(".localhost")) return true;
        // SslRules takes TLS server names only; a name with an underscore still belongs to its *.parent.
        return c.names().matches(h.replace('_', '-'));
    }

    private static boolean isLocal(InetAddress a) {
        if (a.isLoopbackAddress() || a.isAnyLocalAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress()) return true;
        if (a instanceof Inet6Address) return (a.getAddress()[0] & 0xfe) == 0xfc; // unique local, fc00::/7
        return Network.isOwnAddress(a.getHostAddress());
    }

    // ── What is typed ───────────────────────────────────────────

    /** Why {@code server} cannot be used while the proxy service has port {@code servicePort}, or null. */
    public static Problem problem(String server, int servicePort) {
        InetSocketAddress a = parseServer(server);
        if (a == null) return Problem.FORMAT;
        if (a.getPort() != servicePort && a.getPort() != ReverseProxyServer.getConfig().getHttps().getPort()) return null;
        String h = a.getHostString().toLowerCase(Locale.ROOT);
        InetAddress ip = literal(h);
        boolean own = h.equals("localhost") || h.endsWith(".localhost")
                || ip != null && (ip.isLoopbackAddress() || ip.isAnyLocalAddress() || Network.isOwnAddress(h));
        return own ? Problem.SELF : null;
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
            if (host.indexOf(':') < 0 || literal(host) == null) return null;
        } else if (IPV4.matcher(host).matches()) {
            if (literal(host) == null) return null;
        } else if (host.length() > 253 || !NAME.matcher(host).matches() || host.contains("..")) {
            return null;
        }
        return InetSocketAddress.createUnresolved(host, port);
    }

    /** {@code host:port} as it is typed. */
    public static String describe(InetSocketAddress a) {
        String h = a.getHostString();
        return (h.indexOf(':') >= 0 ? "[" + h + "]" : h) + ":" + a.getPort();
    }

    /** Whether a line of the exception list can be saved: one of {@link SslRules}', or an IP address. */
    public static boolean validException(String line) {
        return SslRules.valid(line) || literal(line.strip()) != null;
    }

    /** The numbers (from 1) of the exception list's lines that cannot be saved. */
    public static List<Integer> exceptionProblems(String text) {
        List<Integer> out = new ArrayList<>();
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) if (!validException(lines[i])) out.add(i + 1);
        return out;
    }

    private static Set<String> addresses(String text) {
        Set<String> out = new HashSet<>();
        for (String line : text.split("\n")) {
            InetAddress ip = literal(line.strip());
            if (ip != null) out.add(ip.getHostAddress());
        }
        return Set.copyOf(out);
    }

    /** The address {@code s} is written as, or null when it is not an IP address; nothing is looked up. */
    private static InetAddress literal(String s) {
        if (IPV4.matcher(s).matches()) {
            for (String part : s.split("\\.")) if (Integer.parseInt(part) > 255) return null;
        } else if (s.indexOf(':') < 0 || !s.matches("[0-9a-fA-F:.]+")) {
            return null;
        }
        try {
            return InetAddress.getByName(s); // digits or a colon: never a name
        } catch (UnknownHostException e) {
            return null;
        }
    }
}
