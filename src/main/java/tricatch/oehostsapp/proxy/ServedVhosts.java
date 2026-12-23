package tricatch.oehostsapp.proxy;

import tricatch.oehostsapp.hosts.HostsRules;
import tricatch.oehostsapp.net.Network;
import tricatch.oehostsapp.store.Store;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;

/**
 * What the reverse proxy serves: the selected vhosts merged ({@link Vhosts#served}) without the
 * domains the SSL proxy takes over. The SSL proxy sends every selected domain to the reverse proxy,
 * where a vhost would answer it even though no hosts profile points the domain at this PC; such a
 * domain is left out, so it goes where the hosts profiles or DNS say ({@link SslProxy}) and is still
 * decrypted. A domain a selected profile does point at this PC keeps its vhost (without it the
 * reverse proxy would connect to itself).
 *
 * <p>Derived from the store on every use, never stored: the vhosts' own switches stay as they are.
 *
 * @param yaml    the merged YAML, empty when there is nothing to serve
 * @param leftOut the domains (lower case, sorted) of the selected vhosts that are left out
 */
public record ServedVhosts(String yaml, List<String> leftOut) {

    /** Everything the result depends on; equal inputs serve the same routes. */
    record Inputs(List<String> vhosts, List<String> hosts, boolean ssl, String domains) {
        static Inputs of(Store store) {
            synchronized (store) {
                return new Inputs(store.selectedContents(Store.Kind.VHOSTS), store.selectedContents(Store.Kind.HOSTS),
                        store.data.settings.sslProxy.enabled, store.data.settings.sslProxy.domains);
            }
        }
    }

    public static ServedVhosts of(Store store) {
        return of(Inputs.of(store));
    }

    static ServedVhosts of(Inputs in) {
        TreeSet<String> out = new TreeSet<>();
        SslRules ssl = in.ssl() ? SslRules.parse(in.domains()) : SslRules.NONE;
        if (ssl.selectsAny()) {
            List<HostsRules.Rule> hosts = HostsRules.active(in.hosts());
            for (String domain : Vhosts.domains(in.vhosts())) {
                if (ssl.matches(domain) && !pointsHere(hosts, domain)) out.add(domain);
            }
        }
        return new ServedVhosts(Vhosts.served(in.vhosts(), out), List.copyOf(out));
    }

    /**
     * Whether the selected profiles send {@code domain} to this PC. A line naming the domain itself
     * decides, as in the proxy service; else the first {@code *} line Chrome's
     * {@code --host-resolver-rules} would apply to it.
     */
    private static boolean pointsHere(List<HostsRules.Rule> hosts, String domain) {
        String wildcard = null;
        for (HostsRules.Rule r : hosts) {
            String host = r.host().toLowerCase(Locale.ROOT);
            if (host.equals(domain)) return isThisPc(r.ip());
            if (wildcard == null && host.indexOf('*') >= 0 && glob(host, domain)) wildcard = r.ip();
        }
        return wildcard != null && isThisPc(wildcard);
    }

    /** Whether {@code pattern}, where {@code *} stands for any text, matches all of {@code s}. */
    private static boolean glob(String pattern, String s) {
        int p = 0, i = 0, star = -1, from = 0;
        while (i < s.length()) {
            if (p < pattern.length() && pattern.charAt(p) == '*') {
                star = p++;
                from = i;
            } else if (p < pattern.length() && pattern.charAt(p) == s.charAt(i)) {
                p++;
                i++;
            } else if (star >= 0) {
                p = star + 1;
                i = ++from;
            } else {
                return false;
            }
        }
        while (p < pattern.length() && pattern.charAt(p) == '*') p++;
        return p == pattern.length();
    }

    private static boolean isThisPc(String ip) {
        if (Network.ALL.equals(ip) || Network.isOwnAddress(ip)) return true;
        if (ip.indexOf(':') < 0) return false;
        try {
            InetAddress a = InetAddress.getByName(ip); // an IPv6 literal: never looked up
            return a.isLoopbackAddress() || a.isAnyLocalAddress() || java.net.NetworkInterface.getByInetAddress(a) != null;
        } catch (UnknownHostException | java.net.SocketException e) {
            return false;
        }
    }
}
