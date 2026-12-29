package tricatch.oehostsapp.proxy;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * A captured request as a curl command. curl connects by itself, not through the app's proxies, so a
 * host of the selected hosts profiles gets a {@code --resolve}: without it the command would reach
 * the real server where the captured request reached the development one.
 *
 * <p>For PowerShell, and for bash as soon as something is not ASCII, the options go in through
 * curl's standard input ({@code -K -}) instead of as arguments: curl on Windows turns its arguments
 * into the system's ANSI code page (Korean text in a body would arrive broken), and PowerShell's
 * versions disagree on how to quote them.
 */
public final class CurlCommand {

    /** The shell the command is pasted into. */
    public enum Shell { POWERSHELL, BASH }

    /** A long option without its dashes; {@code value} null for a switch. */
    private record Option(String name, String value) {}

    private static final boolean WINDOWS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).startsWith("windows");

    private CurlCommand() {}

    /**
     * The command, or null when the body is not text. {@code ip} is where the hosts profiles send
     * the host, or null. {@code ca} is this app's CA certificate (or null): a command that ends at
     * the embedded reverse proxy names it, so it works without the CA being registered. Without
     * {@code verify} curl accepts any certificate ({@code -k}).
     */
    public static String of(Captured x, Shell shell, String ip, Path ca, boolean verify) {
        List<Option> options = options(x, shell, ip, ca, verify);
        if (options == null) return null;
        if (shell == Shell.POWERSHELL) {
            return "& { $OutputEncoding = [Text.UTF8Encoding]::new($false); @'\n" + config(options) + "'@ | curl.exe -K - }";
        }
        boolean ascii = options.stream().allMatch(o -> o.value() == null || o.value().chars().allMatch(c -> c < 0x80));
        return ascii ? arguments(options) : "curl -K - <<'EOF'\n" + config(options) + "EOF";
    }

    private static List<Option> options(Captured x, Shell shell, String ip, Path ca, boolean verify) {
        List<Option> out = new ArrayList<>();
        boolean body = x.requestBody() != null && x.requestBody().length > 0;
        out.add(new Option("url", x.url()));
        // curl sends GET without a body and POST with one by itself; a HEAD by name would wait for a body.
        if ("HEAD".equals(x.method())) out.add(new Option("head", null));
        else if (!x.method().equals(body ? "POST" : "GET")) out.add(new Option("request", x.method()));
        // Brackets and braces in a URL are curl's own patterns otherwise.
        if (x.url().matches(".*[\\[\\]{}].*")) out.add(new Option("globoff", null));
        if (ip != null) {
            ForwardProxy.HostPort target = x.target();
            String to = ip.indexOf(':') >= 0 ? "[" + ip + "]" : ip;
            out.add(new Option("resolve", target.host() + ":" + target.port() + ":" + to));
            if (x.https() && verify && (ip.startsWith("127.") || "::1".equals(ip))) {
                if (ca != null) out.add(new Option("cacert", ca.toAbsolutePath().toString().replace('\\', '/')));
                // Windows' curl (Git Bash's as well) asks for a revocation list, which this app's own CA does not have.
                if (shell == Shell.POWERSHELL || WINDOWS) out.add(new Option("ssl-no-revoke", null));
            }
        }
        if (x.https() && !verify) out.add(new Option("insecure", null));
        for (String[] h : Captured.ownHeaders(x.request())) {
            String name = h[0].toLowerCase(Locale.ROOT);
            if (name.equals("host") && h[1].equalsIgnoreCase(x.authority())) continue;
            // The body below is the text itself.
            if (name.equals("content-encoding") && body) continue;
            if (name.equals("accept-encoding")) {
                out.add(new Option("compressed", null)); // curl asks for what it can undo
                continue;
            }
            // "Name;" is how curl sends a header without a value.
            out.add(new Option("header", h[1].isEmpty() ? h[0] + ";" : h[0] + ": " + h[1]));
        }
        if (body) {
            String text = ProxyMonitor.bodyText(x.requestBody(), x.request());
            if (text == null || text.indexOf('\0') >= 0) return null;
            // Without one curl would claim a form.
            if (ProxyMonitor.header(x.request(), "Content-Type") == null) out.add(new Option("header", "Content-Type:"));
            out.add(new Option("data-raw", text));
        }
        return out;
    }

    private static String arguments(List<Option> options) {
        List<String> args = new ArrayList<>();
        for (Option o : options) {
            String name = switch (o.name()) {
                case "url" -> "";
                case "header" -> "-H ";
                case "request" -> "-X ";
                case "insecure" -> "-k";
                default -> "--" + o.name() + (o.value() == null ? "" : " ");
            };
            args.add(name + (o.value() == null ? "" : "'" + o.value().replace("'", "'\\''") + "'"));
        }
        return "curl " + String.join(" \\\n  ", args);
    }

    /** One option per line, in curl's config file syntax; no line can end a here-document early. */
    private static String config(List<Option> options) {
        StringBuilder b = new StringBuilder();
        for (Option o : options) {
            b.append(o.name());
            if (o.value() != null) {
                b.append(" = \"").append(o.value().replace("\\", "\\\\").replace("\"", "\\\"")
                        .replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")).append('"');
            }
            b.append('\n');
        }
        return b.toString();
    }
}
