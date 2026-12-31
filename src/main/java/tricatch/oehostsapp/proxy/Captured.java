package tricatch.oehostsapp.proxy;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * One request of the Network tab with its response, taken out of the tab's row for what is done with
 * it: {@link CurlCommand}, {@link HarFile}, {@link Resend}. The bodies are shared with the row, never
 * written into.
 *
 * @param forward     the proxy service relayed it (plain HTTP), else it passed oe-proxy (HTTPS)
 * @param url         the whole URL, as it went to the server
 * @param request     the request as it went to the server: the request line, then {@code Name: value}
 * @param original    the request as it was received when Rewrite changed it, else null
 * @param requestBody as sent, still with its {@code Content-Encoding}; null for none or {@code missing}
 * @param requestMissing  why the request body is not there although one was sent, or null
 * @param responseMissing likewise for the response
 * @param status      null while there is no response
 * @param startedAt   ms; {@code answeredAt} and {@code endedAt} are 0 when not known
 */
public record Captured(boolean forward, String method, String url,
                       List<String> request, List<String> original, byte[] requestBody, Missing requestMissing,
                       Integer status, List<String> response, byte[] responseBody, Missing responseMissing,
                       boolean mocked, long startedAt, long answeredAt, long endedAt) {

    /** Why a body that was sent is not at hand. */
    public enum Missing { TOO_LARGE, DROPPED, NOT_CAPTURED }

    /** Headers of one connection or of the body's framing: whoever sends the request again makes its own. */
    private static final Set<String> CONNECTION_HEADERS = Set.of("connection", "keep-alive", "proxy-connection",
            "proxy-authorization", "transfer-encoding", "content-length", "te", "trailer", "upgrade", "expect");

    /** Why the body {@code headers} announce is not there, or null: it is, or there was none. */
    public static Missing missing(byte[] body, List<String> headers, boolean tooLarge, boolean dropped) {
        if (tooLarge) return Missing.TOO_LARGE;
        if (body != null && body.length > 0) return null;
        String length = ProxyMonitor.header(headers, "Content-Length");
        boolean announced = length != null ? !"0".equals(length.strip())
                : ProxyMonitor.header(headers, "Transfer-Encoding") != null;
        if (!announced) return null;
        return dropped ? Missing.DROPPED : Missing.NOT_CAPTURED;
    }

    /** The whole URL before Rewrite changed its path and query: the one a request sent again starts with. */
    public String receivedUrl() {
        if (original == null || original.isEmpty()) return url;
        String[] line = original.get(0).split(" ", 3);
        return line.length < 2 || !line[1].startsWith("/") ? url
                : url.substring(0, url.indexOf("://") + 3) + authority() + line[1];
    }

    /** The host and port of {@link #url} ({@code URI} refuses names with an underscore, and more a browser sends). */
    ForwardProxy.HostPort target() {
        return ForwardProxy.HostPort.parse(authority(), https() ? 443 : 80);
    }

    public boolean https() {
        return url.regionMatches(true, 0, "https://", 0, 8);
    }

    /** {@code host[:port]} as {@link #url} has it, without a user name. */
    String authority() {
        int start = url.indexOf("://") + 3, end = start;
        while (end < url.length() && "/?#".indexOf(url.charAt(end)) < 0) end++;
        String a = url.substring(start, end);
        return a.substring(a.lastIndexOf('@') + 1);
    }

    /** The host of {@link #url}. */
    public String host() {
        return target().host();
    }

    /** Whether sending it again may change something on the server (not GET, HEAD or OPTIONS). */
    public boolean changesData() {
        return !Set.of("GET", "HEAD", "OPTIONS").contains(method.toUpperCase(Locale.ROOT));
    }

    /** Whether it is a WebSocket's opening request, which means nothing without the connection after it. */
    public boolean webSocket() {
        return "websocket".equalsIgnoreCase(ProxyMonitor.header(request, "Upgrade"));
    }

    /** The headers of {@code lines} (without its first line) that belong to the request itself. */
    static List<String[]> ownHeaders(List<String> lines) {
        List<String[]> out = new ArrayList<>();
        for (String[] h : headers(lines)) {
            if (!CONNECTION_HEADERS.contains(h[0].toLowerCase(Locale.ROOT))) out.add(h);
        }
        return out;
    }

    /** {@code Name: value} lines as pairs, the first line (request or status line) left out. */
    static List<String[]> headers(List<String> lines) {
        List<String[]> out = new ArrayList<>();
        for (int i = 1; i < lines.size(); i++) {
            int c = lines.get(i).indexOf(':');
            if (c > 0) out.add(new String[]{lines.get(i).substring(0, c).strip(), lines.get(i).substring(c + 1).strip()});
        }
        return out;
    }
}
