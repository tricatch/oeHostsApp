package tricatch.oehostsapp.proxy;

import tricatch.oe.proxy.rewrite.RewriteRules;

import java.util.List;
import java.util.regex.Pattern;

/**
 * What the Rewrite wizard collects for a new rule: what it matches and the one thing it does. It
 * only writes the rule's YAML ({@link #yaml}); the check is oe-proxy's ({@link RewriteRules#problems}
 * on that text), so the wizard refuses exactly what the rules editor refuses.
 *
 * @param name    the rule's name; blank for {@link #defaultName}
 * @param host    the host it matches (a name, or {@code *.name})
 * @param path    a request path (the query is dropped); blank for every path
 * @param below   whether the path and everything below it match, not only the path itself
 * @param method  the method it matches; blank for every method
 * @param action  what the rule does
 * @param side    whose headers {@link Action#HEADER} changes
 * @param headers header changes ({@link Action#HEADER}), the mock answer's headers ({@link Action#MOCK}), or query
 *                parameter changes ({@link Action#URL} without a body)
 * @param status  the status to send, as typed ({@link Action#STATUS}, {@link Action#MOCK}; blank for none with a mock)
 * @param delay   how long to hold the response back, in milliseconds as typed ({@link Action#DELAY}, {@link Action#MOCK};
 *                blank for none with a mock)
 * @param body    the body ({@link Action#RESPONSE_BODY}, {@link Action#REQUEST_BODY}, {@link Action#MOCK}; null for none with a mock), or the replacements in
 *                the path and query ({@link Action#URL})
 */
public record NewRewriteRule(String name, String host, String path, boolean below, String method,
                             Action action, Side side, List<Header> headers, String status, String delay, Body body) {

    /** The one thing a wizard-made rule does. */
    public enum Action { RESPONSE_BODY, MOCK, HEADER, STATUS, DELAY, URL, REQUEST_BODY }

    public enum Side { REQUEST, RESPONSE }

    /** A header to set ({@code value} not null) or to remove. */
    public record Header(String name, String value) {
        /** The header change as the rules write it: {@code "Name: value"} or {@code "--Name"}. */
        public String line() {
            return value == null ? "--" + name.strip() : name.strip() + ": " + value.strip();
        }

        /** The same as a query parameter change: {@code "name=value"} or {@code "--name"}. */
        String queryLine() {
            return value == null ? "--" + name.strip() : name.strip() + "=" + value.strip();
        }
    }

    /** Often used response header changes, offered by the wizard as templates. */
    public static final List<Header> RESPONSE_TEMPLATES = List.of(
            new Header("Content-Type", "application/json; charset=utf-8"),
            new Header("Content-Type", "text/html; charset=utf-8"),
            new Header("Content-Type", "text/plain; charset=utf-8"),
            new Header("Access-Control-Allow-Origin", "*"),
            new Header("Access-Control-Allow-Credentials", "true"),
            new Header("Access-Control-Allow-Headers", "*"),
            new Header("Access-Control-Allow-Methods", "*"),
            new Header("Cache-Control", "no-store"),
            new Header("Content-Security-Policy", null),
            new Header("X-Frame-Options", null),
            new Header("Strict-Transport-Security", null));

    /** Often used request header changes, offered by the wizard as templates. */
    public static final List<Header> REQUEST_TEMPLATES = List.of(
            new Header("Authorization", "Bearer "),
            new Header("Cookie", ""),
            new Header("Cache-Control", "no-cache"),
            new Header("Authorization", null),
            new Header("Cookie", null),
            new Header("If-None-Match", null),
            new Header("If-Modified-Since", null));

    /** Several header changes offered as one template; {@code key} is its message key. */
    public record Bundle(String key, List<Header> headers) {}

    /** For responses: the browser keeps nothing, so every load asks the server; no cookie is stored. */
    public static final List<Bundle> RESPONSE_BUNDLES = List.of(
            new Bundle("app.rewrite.wizard.bundle.noCache", List.of(
                    new Header("Cache-Control", "no-store"),
                    new Header("ETag", null),
                    new Header("Last-Modified", null),
                    new Header("Expires", null))),
            new Bundle("app.rewrite.wizard.bundle.noSetCookie", List.of(new Header("Set-Cookie", null))));

    /** For requests: the server cannot answer 304 from what the browser has; no cookie is sent. */
    public static final List<Bundle> REQUEST_BUNDLES = List.of(
            new Bundle("app.rewrite.wizard.bundle.noRevalidate", List.of(
                    new Header("Cache-Control", "no-cache"),
                    new Header("Pragma", "no-cache"),
                    new Header("If-None-Match", null),
                    new Header("If-Modified-Since", null))),
            new Bundle("app.rewrite.wizard.bundle.noCookie", List.of(new Header("Cookie", null))));

    /** A body: the whole of it from {@code text} or {@code file}, or the {@code replace} edits of the original. */
    public record Body(String text, String file, List<Replace> replace) {
        public static Body text(String text) {
            return new Body(text, null, List.of());
        }

        public static Body file(String file) {
            return new Body(null, file, List.of());
        }

        public static Body replace(List<Replace> replace) {
            return new Body(null, null, replace);
        }
    }

    public record Replace(String find, String with, boolean regex) {}

    private static final Pattern NUMBER = Pattern.compile("^[0-9]{1,9}$");
    private static final Pattern TOKEN = Pattern.compile("^[A-Za-z]+$");

    public NewRewriteRule {
        headers = headers == null ? List.of() : List.copyOf(headers);
    }

    /** A rule without a delay. */
    public NewRewriteRule(String name, String host, String path, boolean below, String method,
                          Action action, Side side, List<Header> headers, String status, Body body) {
        this(name, host, path, below, method, action, side, headers, status, null, body);
    }

    /** The host as it goes into the rule: no port, no trailing dot, lower case. */
    public String hostName() {
        String h = host == null ? "" : host.strip();
        return h.startsWith("*.") ? "*." + Rewrite.serverName(h.substring(2)) : Rewrite.serverName(h);
    }

    /** The path pattern the rule matches, or null for every path. */
    public String pathPattern() {
        String p = path == null ? "" : path.strip();
        int q = p.indexOf('?');
        if (q >= 0) p = p.substring(0, q);
        if (p.isEmpty()) return null;
        if (!below) return p;
        return p.endsWith("/") ? p + "**" : p + "/**";
    }

    /** "GET api.example.com/v1/users", the name a rule gets when none is typed. */
    public String defaultName() {
        String m = method == null || method.isBlank() ? "" : method.strip().toUpperCase(java.util.Locale.ROOT) + " ";
        String p = pathPattern();
        return m + hostName() + (p == null ? "" : p);
    }

    /** The rule as one item of the rules' YAML list, ending with a newline. */
    public String yaml() {
        StringBuilder b = new StringBuilder();
        String n = name == null || name.isBlank() ? defaultName() : name.strip();
        // Without a name (nothing typed yet) oe-proxy labels the rule by its position.
        b.append(n.isBlank() ? "- " : "- name: " + Rewrite.quote(n) + "\n  ")
                .append("match:\n")
                .append("    host: ").append(Rewrite.quote(hostName())).append('\n');
        String p = pathPattern();
        if (p != null) b.append("    path: ").append(Rewrite.quote(p)).append('\n');
        if (method != null && !method.isBlank()) {
            String m = method.strip();
            b.append("    method: [").append(TOKEN.matcher(m).matches() ? m.toUpperCase(java.util.Locale.ROOT) : Rewrite.quote(m)).append("]\n");
        }
        switch (action) {
            case RESPONSE_BODY -> body(b.append("  response:\n"), body);
            case REQUEST_BODY -> body(b.append("  request:\n"), body);
            case STATUS -> number(b.append("  response:\n"), "status", status == null ? "" : status);
            case DELAY -> number(b.append("  response:\n"), "delay", delay == null ? "" : delay);
            case URL -> {
                b.append("  request:\n");
                if (body != null) replaces(b.append("    url:\n"), body.replace());
                else lines(b, "query", headers.stream().map(Header::queryLine).toList());
            }
            case HEADER -> headers(b.append(side == Side.REQUEST ? "  request:\n" : "  response:\n"), headers);
            case MOCK -> {
                b.append("  response:\n").append("    mock: true\n");
                if (status != null && !status.isBlank()) number(b, "status", status);
                if (delay != null && !delay.isBlank()) number(b, "delay", delay);
                if (!headers.isEmpty()) headers(b, headers);
                if (body != null) body(b, body);
            }
        }
        return b.toString();
    }

    /** A number as a number (oe-proxy checks its range); anything else quoted, which oe-proxy refuses for these keys. */
    private static void number(StringBuilder b, String key, String value) {
        String s = value.strip();
        b.append("    ").append(key).append(": ").append(NUMBER.matcher(s).matches() ? s : Rewrite.quote(s)).append('\n');
    }

    private static void headers(StringBuilder b, List<Header> headers) {
        lines(b, "header", headers.stream().map(Header::line).toList());
    }

    private static void lines(StringBuilder b, String key, List<String> lines) {
        b.append("    ").append(key).append(":\n");
        if (lines.isEmpty()) b.append("      []\n");
        for (String l : lines) b.append("      - ").append(Rewrite.quote(l)).append('\n');
    }

    private static void replaces(StringBuilder b, List<Replace> replaces) {
        b.append("      replace:\n");
        for (Replace r : replaces) {
            b.append("        - find: ").append(Rewrite.quote(r.find())).append('\n')
                    .append("          with: ").append(Rewrite.quote(r.with())).append('\n');
            if (r.regex()) b.append("          regex: true\n");
        }
    }

    private static void body(StringBuilder b, Body body) {
        b.append("    body:\n");
        if (body == null) {
            b.append("      {}\n");
            return;
        }
        if (body.text() != null) b.append("      text: ").append(Rewrite.literal(body.text(), 8));
        if (body.file() != null) b.append("      file: ").append(Rewrite.quote(body.file().strip())).append('\n');
        if (!body.replace().isEmpty()) replaces(b, body.replace());
        if (body.text() == null && body.file() == null && body.replace().isEmpty()) b.append("      {}\n");
    }
}
