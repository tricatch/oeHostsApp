package tricatch.oehostsapp.proxy;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * A list of hosts as typed, one per line: {@link SslRules}' lines ({@code name}, {@code *.name},
 * {@code *}, {@code !} before one to leave it out, {@code #} comments) or an IP address. Used where
 * plain IP addresses count too: the external proxy's exceptions and the blocked hosts.
 */
public record HostList(SslRules names, Set<String> addresses) {

    public static final HostList NONE = new HostList(SslRules.NONE, Set.of());

    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");

    public static HostList parse(String text) {
        Set<String> ips = new HashSet<>();
        for (String line : text.split("\n")) {
            InetAddress ip = literal(line.strip());
            if (ip != null) ips.add(ip.getHostAddress());
        }
        return new HostList(SslRules.parse(text), Set.copyOf(ips));
    }

    /** Whether nothing can match. */
    public boolean isEmpty() {
        return addresses.isEmpty() && !names.selectsAny();
    }

    /** Whether {@code host} (a name or an IP address, without a port) is on the list. */
    public boolean matches(String host) {
        String h = normalize(host);
        InetAddress ip = literal(h);
        if (ip != null) return addresses.contains(ip.getHostAddress());
        // SslRules takes TLS server names only; a name with an underscore still belongs to its *.parent.
        return names.matches(h.replace('_', '-'));
    }

    /** Whether a {@code !} line leaves {@code host} out. */
    public boolean excludes(String host) {
        return names.excludes(normalize(host));
    }

    /** Whether a line can be saved: an entry, a comment or blank. */
    public static boolean valid(String line) {
        return SslRules.valid(line) || literal(line.strip()) != null;
    }

    /** The numbers (from 1) of the lines that cannot be saved. */
    public static List<Integer> problems(String text) {
        List<Integer> out = new ArrayList<>();
        String[] lines = text.split("\n", -1);
        for (int i = 0; i < lines.length; i++) if (!valid(lines[i])) out.add(i + 1);
        return out;
    }

    /** {@code text} with {@code host} on a line of its own at the end, or as it is when it already matches. */
    public static String with(String text, String host) {
        if (parse(text).matches(host)) return text;
        return text + (text.isEmpty() || text.endsWith("\n") ? "" : "\n") + normalize(host) + "\n";
    }

    /** {@code text} without the lines that name {@code host} itself; a {@code *} line that matches it stays. */
    public static String without(String text, String host) {
        String h = normalize(host);
        return text.lines().filter(l -> !normalize(l.strip()).equals(h)).map(l -> l + "\n").collect(Collectors.joining());
    }

    /** Lower case, without IPv6 brackets or the trailing dot. */
    static String normalize(String host) {
        String h = host.toLowerCase(Locale.ROOT);
        if (h.startsWith("[") && h.endsWith("]")) h = h.substring(1, h.length() - 1);
        return h.endsWith(".") ? h.substring(0, h.length() - 1) : h;
    }

    /** The address {@code s} is written as, or null when it is not an IP address; nothing is looked up. */
    static InetAddress literal(String s) {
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
