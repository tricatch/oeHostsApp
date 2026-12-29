package tricatch.oehostsapp.proxy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;
import org.yaml.snakeyaml.nodes.NodeTuple;
import org.yaml.snakeyaml.nodes.ScalarNode;
import org.yaml.snakeyaml.nodes.SequenceNode;
import org.yaml.snakeyaml.DumperOptions;
import tricatch.oe.proxy.ReverseProxyServer;
import tricatch.oe.proxy.rewrite.RewriteRule;
import tricatch.oe.proxy.rewrite.RewriteRules;
import tricatch.oehostsapp.store.Store;

import java.io.StringReader;
import java.util.List;
import java.util.Locale;

/**
 * The Network tab's Rewrite: changes oe-proxy makes to the requests and responses it relays (the
 * SSL proxy's decrypted domains and the vhosts). The syntax, its check and the changes themselves
 * are oe-proxy's ({@link RewriteRules}); this class puts the stored rules in force and edits their
 * text for the screens.
 */
public final class Rewrite {

    private static final Logger log = LoggerFactory.getLogger(Rewrite.class);

    /** The largest captured response body copied into a new rule as its text. */
    public static final int MAX_DRAFT_BODY = 256 * 1024;

    private Rewrite() {}

    /**
     * Puts the stored rules in force: none while the switch is off or the stored text has problems
     * (the screens refuse to store such text; a hand-edited data file may still hold it).
     */
    public static void apply(Store store) {
        boolean on;
        String text;
        synchronized (store) {
            on = store.data.settings.rewrite.enabled;
            text = store.data.settings.rewrite.rules;
        }
        // The rules are this PC's user's own: a body.file reads nothing they could not read anyway.
        ReverseProxyServer.setRewriteFileAccess(true);
        RewriteRules rules = RewriteRules.NONE;
        if (on) {
            try {
                rules = RewriteRules.parse(text);
            } catch (IllegalArgumentException e) {
                log.warn("rewrite rules not applied: {}", e.getMessage());
            }
        }
        ReverseProxyServer.setRewriteRules(rules);
        log.info("rewrite: {}", !on ? "off" : rules.isEmpty() ? "on, no enabled rule" : "on, " + rules.rules().size() + " rule(s)");
    }

    /** {@code rules} parsed, or {@link RewriteRules#NONE} when it has problems. */
    public static RewriteRules parseOrNone(String rules) {
        try {
            return RewriteRules.parse(rules);
        } catch (IllegalArgumentException e) {
            return RewriteRules.NONE;
        }
    }

    // ── Reach ──────────────────────────────────────────────────

    /**
     * Whether requests for {@code host} (a rule's host: a name or {@code *.name}) pass oe-proxy,
     * where the rules apply: a selected vhost serves it, or the SSL proxy is on and decrypts it.
     */
    public static boolean reaches(Store store, String host) {
        String name = host.startsWith("*.") ? "x" + host.substring(1) : host;
        boolean ssl;
        String domains;
        List<String> vhosts;
        synchronized (store) {
            ssl = store.data.settings.sslProxy.enabled;
            domains = store.data.settings.sslProxy.domains;
            vhosts = store.selectedContents(Store.Kind.VHOSTS);
        }
        if (Vhosts.domains(vhosts).contains(name)) return true;
        return ssl && SslRules.decryptable(name) && SslRules.parse(domains).matches(name);
    }

    // ── Editing the text ───────────────────────────────────────

    /**
     * A new rule for one captured request, for the user to finish: it matches the request's host,
     * path and method, and either sets {@code body} as the response body or leaves examples of the
     * changes commented out (then it changes nothing yet, which {@link RewriteRules#problems} says).
     *
     * @param host the request's Host, with or without a port
     * @param path the request path, with or without the query
     * @param body the captured response body as text, or null
     */
    public static String draft(String method, String host, String path, String body) {
        String h = serverName(host);
        String p = path == null || path.isEmpty() ? "/" : path;
        int q = p.indexOf('?');
        if (q >= 0) p = p.substring(0, q);
        StringBuilder b = new StringBuilder();
        b.append("- name: ").append(quote(method + " " + h + p)).append('\n')
                .append("  match:\n")
                .append("    host: ").append(quote(h)).append('\n')
                .append("    path: ").append(quote(p)).append('\n')
                .append("    method: [").append(method).append("]\n");
        if (body == null) {
            b.append("  # request:\n")
                    .append("  #   url:\n")
                    .append("  #     replace:\n")
                    .append("  #       - { find: \"/v1/\", with: \"/v2/\" }\n")
                    .append("  #   query:\n")
                    .append("  #     - \"debug=1\"\n")
                    .append("  #     - \"--token\"\n")
                    .append("  #   header:\n")
                    .append("  #     - \"X-Debug: 1\"\n")
                    .append("  #     - \"--Cookie\"\n")
                    .append("  response:\n")
                    .append("    # mock: true\n")
                    .append("    # status: 200\n")
                    .append("    # header:\n")
                    .append("    #   - \"Access-Control-Allow-Origin: *\"\n")
                    .append("    #   - \"--Content-Security-Policy\"\n")
                    .append("    # body:\n")
                    .append("    #   text: |\n")
                    .append("    #     {\"mock\": true}\n")
                    .append("    #   replace:\n")
                    .append("    #     - { find: '\"admin\":false', with: '\"admin\":true' }\n");
        } else {
            b.append("  response:\n")
                    .append("    # mock: true\n")
                    .append("    body:\n")
                    .append("      text: ").append(literal(body, 8));
        }
        return b.toString();
    }

    /** {@code rules} with {@code rule} appended as its last rule. */
    public static String withRule(String rules, String rule) {
        if (rules == null || rules.isBlank()) return rule;
        String base = rules.endsWith("\n") ? rules : rules + "\n";
        return base + (base.endsWith("\n\n") ? "" : "\n") + rule;
    }

    /**
     * {@code rules} with the {@code index}-th rule switched on or off, or null when it cannot be
     * written there (a rule in flow style, or text with problems). Turning a rule on keeps or sets
     * {@code enabled: true}; turning it off sets or adds {@code enabled: false}.
     */
    public static String withEnabled(String rules, int index, boolean on) {
        if (!RewriteRules.problems(rules).isEmpty()) return null;
        Node root;
        try {
            root = new Yaml(new SafeConstructor(new LoaderOptions())).compose(new StringReader(rules));
        } catch (RuntimeException e) {
            return null;
        }
        if (!(root instanceof SequenceNode list) || index < 0 || index >= list.getValue().size()) return null;
        if (!(list.getValue().get(index) instanceof MappingNode rule) || rule.getFlowStyle() == DumperOptions.FlowStyle.FLOW) return null;
        for (NodeTuple t : rule.getValue()) {
            if (t.getKeyNode() instanceof ScalarNode k && "enabled".equals(k.getValue())) {
                Node v = t.getValueNode();
                return rules.substring(0, v.getStartMark().getIndex()) + on + rules.substring(v.getEndMark().getIndex());
            }
        }
        if (on) return rules; // true by default
        Node first = rule.getValue().get(0).getKeyNode();
        int at = first.getStartMark().getIndex();
        return rules.substring(0, at) + "enabled: false\n" + " ".repeat(first.getStartMark().getColumn()) + rules.substring(at);
    }

    /**
     * Whether {@code note} ({@code RewriteRules.N_*}, or null) says that a rule could not be carried out
     * and the client got an error page for it. The other notes are of bodies sent as they were.
     */
    public static boolean failed(String note) {
        return note != null && switch (note) {
            case RewriteRules.N_URL_FAILED, RewriteRules.N_REPLACE_FAILED, RewriteRules.N_FILE_ACCESS,
                 RewriteRules.N_FILE_SIZE, RewriteRules.N_FILE_READ -> true;
            default -> false;
        };
    }

    /**
     * {@code rules} without the {@code index}-th rule, or null when it cannot be cut out (text with
     * problems, or a list written in flow style). The rule goes from its own line to the next rule's,
     * comments and blank lines after it included; removing the last rule leaves an empty text.
     */
    public static String withoutRule(String rules, int index) {
        if (rules == null || !RewriteRules.problems(rules).isEmpty()) return null;
        Node root;
        try {
            root = new Yaml(new SafeConstructor(new LoaderOptions())).compose(new StringReader(rules));
        } catch (RuntimeException e) {
            return null;
        }
        if (!(root instanceof SequenceNode list) || list.getFlowStyle() == DumperOptions.FlowStyle.FLOW) return null;
        List<Node> items = list.getValue();
        if (index < 0 || index >= items.size()) return null;
        int from = lineStart(rules, items.get(index).getStartMark().getIndex());
        int to = index + 1 < items.size() ? lineStart(rules, items.get(index + 1).getStartMark().getIndex()) : rules.length();
        String next = rules.substring(0, from) + rules.substring(to);
        if (next.isBlank()) return "";
        // The last rule gone: no blank lines left at the end.
        return next.stripTrailing() + "\n";
    }

    private static int lineStart(String text, int at) {
        return text.lastIndexOf('\n', Math.max(0, at - 1)) + 1;
    }

    /** The host of a Host header value: without the port and a trailing dot, lower case. */
    static String serverName(String host) {
        String name = host == null ? "" : host.strip();
        if (name.startsWith("[")) {
            int end = name.indexOf(']');
            if (end > 0) name = name.substring(1, end);
        } else {
            int colon = name.lastIndexOf(':');
            if (colon >= 0 && colon == name.indexOf(':')) name = name.substring(0, colon);
        }
        if (name.endsWith(".")) name = name.substring(0, name.length() - 1);
        return name.toLowerCase(Locale.ROOT);
    }

    /** A single-quoted YAML scalar. */
    static String quote(String s) {
        return "'" + s.replace("'", "''") + "'";
    }

    /**
     * A block scalar holding {@code text} exactly, its lines indented by {@code indent} spaces: the
     * indicator line ({@code |2-}, or {@code |2+} to keep trailing newlines) and the lines.
     */
    static String literal(String text, int indent) {
        String t = text.replace("\r\n", "\n").replace('\r', '\n');
        if (t.isEmpty()) return "''\n";
        String chomp = t.endsWith("\n") ? "+" : "-";
        if (t.endsWith("\n")) t = t.substring(0, t.length() - 1);
        StringBuilder b = new StringBuilder("|2").append(chomp).append('\n');
        String pad = " ".repeat(indent);
        for (String line : t.split("\n", -1)) b.append(line.isEmpty() ? "" : pad).append(line).append('\n');
        return b.toString();
    }

    /** The rules that are switched on but do not reach oe-proxy ({@link #reaches}). */
    public static List<RewriteRule> unreached(Store store, RewriteRules rules) {
        return rules.rules().stream().filter(r -> r.enabled() && !reaches(store, r.host())).toList();
    }
}
