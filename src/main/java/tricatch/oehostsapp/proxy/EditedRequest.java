package tricatch.oehostsapp.proxy;

import java.net.IDN;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A captured request as text to change before it is sent again ({@link Resend}): the method, the
 * whole URL, the headers one per line and the body. It starts from the request as it was received,
 * since the Rewrite rules apply again.
 *
 * <p>{@code Host} comes from the URL (the reverse proxy refuses another one), and the connection's and
 * the body's framing headers are made on sending: neither is in {@link #headers}. A header line that
 * starts with {@code #} is not sent.
 *
 * @param body the body as text with {@code \n} line ends, decompressed; empty when there is none
 * @param kept the body as it was, when text would not give the same bytes back; sent unchanged, {@code body} unused
 * @param crlf the body's lines end with CRLF
 */
public record EditedRequest(String method, String url, String headers, String body, byte[] kept, boolean crlf) {

    /** Why it cannot be sent; {@code detail} is the line or header meant, or empty. */
    public record Problem(Code code, String detail) {}

    public enum Code { METHOD, URL, PORT, HEADER, AUTOMATIC, CHARSET }

    private static final Pattern TOKEN = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]+");
    /** Methods whose request says so when it has no body. */
    private static final Set<String> WITH_BODY = Set.of("POST", "PUT", "PATCH");

    /** {@code x} as it was received, to be edited. */
    public static EditedRequest of(Captured x) {
        boolean hasBody = x.requestBody() != null && x.requestBody().length > 0;
        // The only body known is the one sent, so its headers go with it (as in Resend).
        List<String> lines = x.original() != null && !hasBody ? x.original() : x.request();
        String body = "";
        byte[] kept = null;
        boolean crlf = false;
        if (hasBody) {
            byte[] plain = ProxyMonitor.decoded(x.requestBody(), lines);
            String text = ProxyMonitor.bodyText(x.requestBody(), lines);
            crlf = text != null && text.contains("\r\n");
            String shown = text == null ? null : crlf ? text.replace("\r\n", "\n") : text;
            if (shown != null && shown.indexOf('\r') < 0
                    && Arrays.equals(plain, encode(crlf ? shown.replace("\n", "\r\n") : shown, ProxyMonitor.charset(lines)))) {
                body = shown;
            } else {
                kept = x.requestBody();
                crlf = false;
            }
        }
        StringBuilder headers = new StringBuilder();
        for (String[] h : Captured.ownHeaders(lines)) {
            if (h[0].equalsIgnoreCase("Host")) continue;
            if (kept == null && h[0].equalsIgnoreCase("Content-Encoding")) continue; // sent as shown: not compressed
            headers.append(h[0]).append(": ").append(h[1]).append('\n');
        }
        return new EditedRequest(x.method(), receivedUrl(x), headers.toString(), body, kept, crlf);
    }

    /** The URL before Rewrite changed its path; only a request that passed oe-proxy has one. */
    private static String receivedUrl(Captured x) {
        if (x.original() == null || x.original().isEmpty()) return x.url();
        String[] line = x.original().get(0).split(" ", 3);
        return line.length < 2 || !line[1].startsWith("/") ? x.url()
                : x.url().substring(0, x.url().indexOf("://") + 3) + x.authority() + line[1];
    }

    public EditedRequest with(String method, String url, String headers, String body) {
        return new EditedRequest(method, url, headers, body, kept, crlf);
    }

    /** The first reason it cannot be sent, or null. */
    public Problem problem() {
        if (!TOKEN.matcher(method.strip()).matches() || method.strip().equalsIgnoreCase("CONNECT")) return new Problem(Code.METHOD, "");
        String u = sendable(url);
        if (u == null) return new Problem(Code.URL, "");
        if (u.startsWith("https://") && captured(u, List.of(), null).target().port() != 443) return new Problem(Code.PORT, "");
        String[] lines = headers.split("\n", -1);
        for (int i = 0; i < lines.length; i++) {
            if (!validHeader(lines[i])) return new Problem(Code.HEADER, String.valueOf(i + 1));
            String name = nameOf(lines[i]);
            if (name != null && (name.equalsIgnoreCase("Host") || Captured.ownHeaders(List.of("", name + ": x")).isEmpty())) {
                return new Problem(Code.AUTOMATIC, name);
            }
        }
        if (kept == null && bodyBytes() == null) return new Problem(Code.CHARSET, ProxyMonitor.charset(headerLines()).name());
        return null;
    }

    /** Whether a header line can be sent: {@code Name: value}, a line left out with {@code #}, or blank. */
    public static boolean validHeader(String line) {
        String s = line.strip();
        if (s.isEmpty() || s.startsWith("#")) return true;
        int c = s.indexOf(':');
        return c > 0 && TOKEN.matcher(s.substring(0, c)).matches()
                && s.chars().noneMatch(ch -> ch < 0x20 && ch != '\t' || ch == 0x7f);
    }

    private static String nameOf(String line) {
        String s = line.strip();
        return s.isEmpty() || s.startsWith("#") ? null : s.substring(0, s.indexOf(':'));
    }

    /** The host an HTTPS request goes to the reverse proxy for, which has to serve or decrypt it; null for plain HTTP. */
    public String decryptedHost() {
        String u = sendable(url);
        return u == null || !u.startsWith("https://") ? null : captured(u, List.of(), null).host().toLowerCase(Locale.ROOT);
    }

    /** The request to hand to {@link Resend}; only without a {@link #problem}. */
    public Captured toSend() {
        String u = sendable(url);
        byte[] bytes = kept != null ? kept : bodyBytes();
        String m = method.strip();
        boolean https = u.startsWith("https://");
        String authority = captured(u, List.of(), null).authority();
        String path = u.substring(u.indexOf(authority, u.indexOf("://") + 3) + authority.length());
        List<String> lines = new ArrayList<>();
        // The proxy service takes the whole URL, the reverse proxy only the path.
        lines.add(m + " " + (https ? path : u) + " HTTP/1.1");
        lines.add("Host: " + authority);
        List<String> own = headerLines();
        lines.addAll(own.subList(1, own.size()));
        if (bytes.length > 0 || WITH_BODY.contains(m.toUpperCase(Locale.ROOT))) lines.add("Content-Length: " + bytes.length);
        return captured(u, lines, bytes);
    }

    private Captured captured(String u, List<String> lines, byte[] bytes) {
        return new Captured(!u.startsWith("https://"), method.strip(), u, lines, null, bytes, null,
                null, List.of(), null, null, false, 0, 0, 0);
    }

    /** The header lines to send after an empty first line, where a request line would be. */
    private List<String> headerLines() {
        List<String> out = new ArrayList<>(List.of(""));
        for (String l : headers.split("\n")) if (nameOf(l + ":") != null) out.add(l.strip());
        return out;
    }

    private byte[] bodyBytes() {
        return encode(crlf ? body.replace("\n", "\r\n") : body, ProxyMonitor.charset(headerLines()));
    }

    /** {@code s} in {@code cs}, or null when it has characters {@code cs} does not. */
    private static byte[] encode(String s, Charset cs) {
        try {
            ByteBuffer b = cs.newEncoder().encode(CharBuffer.wrap(s));
            byte[] out = new byte[b.remaining()];
            b.get(out);
            return out;
        } catch (CharacterCodingException | UnsupportedOperationException e) {
            return null;
        }
    }

    /**
     * {@code url} as it can stand in a request: an http(s) URL with a host and a path, without a user
     * name or fragment, spaces and characters outside ASCII percent-encoded as a browser does. Null
     * when it is not one.
     */
    static String sendable(String url) {
        String u = url.strip();
        String scheme = u.regionMatches(true, 0, "https://", 0, 8) ? "https://" : u.regionMatches(true, 0, "http://", 0, 7) ? "http://" : null;
        if (scheme == null) return null;
        u = u.substring(scheme.length());
        int hash = u.indexOf('#');
        if (hash >= 0) u = u.substring(0, hash);
        int end = 0;
        while (end < u.length() && "/?".indexOf(u.charAt(end)) < 0) end++;
        String authority = u.substring(0, end), rest = u.substring(end);
        authority = authority.substring(authority.lastIndexOf('@') + 1);
        int close = authority.lastIndexOf(']'), colon = authority.lastIndexOf(':');
        String port = colon > close ? authority.substring(colon) : "";
        String host = authority.substring(0, authority.length() - port.length());
        if (!port.isEmpty() && (!port.matches(":\\d{1,5}") || Integer.parseInt(port.substring(1)) < 1 || Integer.parseInt(port.substring(1)) > 65535)) {
            return null;
        }
        if (!host.matches("\\[[0-9A-Fa-f:.]+]")) {
            try {
                host = IDN.toASCII(host);
            } catch (IllegalArgumentException e) {
                return null;
            }
            if (!host.matches("[A-Za-z0-9_]([A-Za-z0-9_.-]*[A-Za-z0-9_.])?")) return null;
        }
        StringBuilder path = new StringBuilder(rest.startsWith("/") ? "" : "/");
        for (byte b : rest.getBytes(StandardCharsets.UTF_8)) {
            int c = b & 0xff;
            if (c < 0x20 || c == 0x7f) return null;
            if (c == ' ' || c >= 0x80) path.append(String.format("%%%02X", c));
            else path.append((char) c);
        }
        return scheme + host + port + path;
    }
}
