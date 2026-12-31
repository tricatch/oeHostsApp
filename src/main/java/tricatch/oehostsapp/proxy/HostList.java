package tricatch.oehostsapp.proxy;

import java.net.IDN;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * A list of hosts as typed, one per line: {@link SslRules}' lines ({@code name}, {@code *.name},
 * {@code *}, {@code !} before one to leave it out, {@code #} comments), where any host counts, not
 * only what can be a TLS server name: an IP address, a name with an underscore and localhost too, and
 * {@code *} is every one of them. Used for the external proxy's exceptions and the blocked hosts.
 */
public record HostList(SslRules rules) {

    public static final HostList NONE = new HostList(SslRules.NONE);

    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    /** Labels as in {@link SslRules}, underscores allowed; the last one is not a number (an IPv4 address). */
    private static final Pattern NAME = Pattern.compile("(?!(?:.*\\.)?[0-9]+$)"
            + "[a-z0-9_](?:[a-z0-9_-]{0,61}[a-z0-9_])?(?:\\.[a-z0-9_](?:[a-z0-9_-]{0,61}[a-z0-9_])?)*");

    public static HostList parse(String text) {
        return new HostList(SslRules.parse(text, HostList::entryName));
    }

    /** An entry's name or IP address as {@link #canonical} has it, or null when it is neither. */
    private static String entryName(String typed, boolean below) {
        InetAddress ip = literal(typed);
        if (ip != null) return below ? null : ip.getHostAddress();
        try {
            // A name typed in Unicode is compared as browsers send it (punycode).
            String name = normalize(IDN.toASCII(typed));
            return name.length() <= 253 && NAME.matcher(name).matches() ? name : null;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Whether nothing can match. */
    public boolean isEmpty() {
        return !rules.selectsAny();
    }

    /** Whether {@code host} (a name or an IP address, without a port) is on the list. */
    public boolean matches(String host) {
        String h = canonical(host);
        return !h.isEmpty() && rules.selects(h);
    }

    /** Whether a {@code !} line leaves {@code host} out. */
    public boolean excludes(String host) {
        return rules.leavesOut(canonical(host));
    }

    /** Whether a line can be saved: an entry, a comment or blank. */
    public static boolean valid(String line) {
        return SslRules.valid(line, HostList::entryName);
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
        return text + (text.isEmpty() || text.endsWith("\n") ? "" : "\n") + canonical(host) + "\n";
    }

    /** {@code text} without the lines that name {@code host} itself; a {@code *} line that matches it stays. */
    public static String without(String text, String host) {
        SslRules only = new SslRules(false, Set.of(canonical(host)), Set.of(), Set.of(), Set.of());
        return text.lines().filter(l -> !parse(l).rules().equals(only)).map(l -> l + "\n").collect(Collectors.joining());
    }

    /** {@link #normalize}d, an IP address in the one form Java writes it. */
    private static String canonical(String host) {
        String h = normalize(host);
        InetAddress ip = literal(h);
        return ip == null ? h : ip.getHostAddress();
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
