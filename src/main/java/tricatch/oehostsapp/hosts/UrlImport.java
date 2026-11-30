package tricatch.oehostsapp.hosts;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Locale;

/**
 * Importing a profile another oeHostsApp shares: its temporary URL ({@code /temp/<token>/<name>})
 * or its permanent one ({@code /hosts/<token>/<name>}), both answered by that app's proxy service
 * ({@code web.ShareServer}). Only those two URL shapes are accepted. The profile's name comes from
 * the answer's {@code Content-Disposition}, else from the URL's last segment.
 *
 * <p>The request goes straight to the other PC (no proxy, no redirects) with a short timeout and a
 * size cap. That app lets a new device in only after its user allows it ({@code ClientAccess}),
 * so the first try from a new PC is usually {@link Failure#PENDING}.
 */
public final class UrlImport {

    /** Largest profile accepted. */
    public static final int MAX_BYTES = 1024 * 1024;
    /** Connect and answer timeout. */
    public static final Duration TIMEOUT = Duration.ofSeconds(5);

    static final String TEMP_PREFIX = "/temp/";
    static final String HOSTS_PREFIX = "/hosts/";
    /** Must match {@code ForwardProxy.ACCESS_HEADER} and {@code ShareServer.NAME_EXT}. */
    static final String ACCESS_HEADER = "X-OeHosts-Access";
    static final String NAME_EXT = ".oehosts";

    /** Why an import did not get a profile; each has its own message ({@code app.import.url.error.<code>}). */
    public enum Failure {
        FORMAT("format"), EXPIRED("expired"), GONE("gone"), PENDING("pending"), DENIED("denied"),
        UNREACHABLE("unreachable"), TOO_LARGE("large"), BAD_ANSWER("answer");

        public final String code;

        Failure(String code) {
            this.code = code;
        }
    }

    public static final class FailedException extends Exception {
        public final Failure failure;

        FailedException(Failure failure) {
            super(failure.code);
            this.failure = failure;
        }
    }

    /** An accepted URL: where to ask, whether it is a temporary one, and the name its last segment suggests (may be null). */
    public record Target(URI uri, boolean temporary, String slugName) {}

    /** What the other app answered: the profile's name (null when it named none) and its hosts text. */
    public record Profile(String name, String content) {}

    private UrlImport() {}

    /**
     * {@code text} as an oeHostsApp share URL, or null when it is not one: {@code http://host[:port]}
     * then {@code /temp/<token>} or {@code /hosts/<token>}, optionally {@code /<name>}.
     */
    public static Target parse(String text) {
        if (text == null) return null;
        String t = text.strip();
        URI u;
        try {
            u = new URI(t);
        } catch (URISyntaxException e) {
            return null;
        }
        if (u.getScheme() == null || !u.getScheme().toLowerCase(Locale.ROOT).equals("http")) return null;
        if (u.getHost() == null || u.getRawUserInfo() != null || u.getRawQuery() != null || u.getRawFragment() != null) return null;
        String path = u.getRawPath();
        if (path == null) return null;
        boolean temporary;
        String rest;
        if (path.startsWith(TEMP_PREFIX)) {
            temporary = true;
            rest = path.substring(TEMP_PREFIX.length());
        } else if (path.startsWith(HOSTS_PREFIX)) {
            temporary = false;
            rest = path.substring(HOSTS_PREFIX.length());
        } else {
            return null;
        }
        int slash = rest.indexOf('/');
        String token = slash < 0 ? rest : rest.substring(0, slash);
        if (!token.matches("[0-9a-zA-Z-]+")) return null;
        String slug = slash < 0 ? "" : rest.substring(slash + 1);
        if (slug.contains("/")) return null;
        String slugName = null;
        if (!slug.isEmpty()) {
            try {
                slugName = URLDecoder.decode(slug.replace("+", "%2B"), StandardCharsets.UTF_8).strip();
            } catch (IllegalArgumentException e) {
                return null;
            }
            // shareSlug's "_" for a name with nothing to keep.
            if (slugName.isEmpty() || slugName.equals("_")) slugName = null;
        }
        return new Target(u, temporary, slugName);
    }

    /** The client the import uses: straight to the other PC, never through a proxy, no redirects. */
    public static HttpClient client() {
        return HttpClient.newBuilder()
                .proxy(HttpClient.Builder.NO_PROXY)
                .followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(TIMEOUT)
                .build();
    }

    /** Asks the other app for the profile {@code t} names. */
    public static Profile fetch(HttpClient client, Target t) throws FailedException {
        HttpRequest req = HttpRequest.newBuilder(t.uri()).timeout(TIMEOUT).GET().build();
        HttpResponse<InputStream> r;
        try {
            r = client.send(req, HttpResponse.BodyHandlers.ofInputStream());
        } catch (IOException e) {
            // Refused, unknown host, timed out (HttpTimeoutException is one too).
            throw new FailedException(Failure.UNREACHABLE);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new FailedException(Failure.UNREACHABLE);
        }
        try (InputStream in = r.body()) {
            int status = r.statusCode();
            if (status == 404) throw new FailedException(t.temporary() ? Failure.EXPIRED : Failure.GONE);
            if (status == 403) {
                String access = r.headers().firstValue(ACCESS_HEADER).orElse("");
                throw new FailedException("denied".equals(access) ? Failure.DENIED : Failure.PENDING);
            }
            if (status != 200) throw new FailedException(Failure.BAD_ANSWER);
            String type = r.headers().firstValue("Content-Type").orElse("").toLowerCase(Locale.ROOT);
            if (!type.startsWith("text/plain")) throw new FailedException(Failure.BAD_ANSWER);
            byte[] body = in.readNBytes(MAX_BYTES + 1);
            if (body.length > MAX_BYTES) throw new FailedException(Failure.TOO_LARGE);
            String content = new String(body, StandardCharsets.UTF_8);
            String name = nameFrom(r.headers().firstValue("Content-Disposition").orElse(null));
            return new Profile(name != null ? name : t.slugName(), content);
        } catch (IOException e) {
            throw new FailedException(Failure.UNREACHABLE);
        }
    }

    /**
     * The profile name in a {@code Content-Disposition}'s {@code filename*=UTF-8''...} (RFC 5987),
     * without the {@code .oehosts} extension; null when there is none or it does not decode.
     */
    static String nameFrom(String disposition) {
        if (disposition == null) return null;
        for (String part : disposition.split(";")) {
            String p = part.strip();
            if (!p.toLowerCase(Locale.ROOT).startsWith("filename*=")) continue;
            String v = p.substring("filename*=".length()).strip();
            if (!v.toLowerCase(Locale.ROOT).startsWith("utf-8''")) return null;
            String name;
            try {
                name = URLDecoder.decode(v.substring("utf-8''".length()).replace("+", "%2B"), StandardCharsets.UTF_8);
            } catch (IllegalArgumentException e) {
                return null;
            }
            if (name.toLowerCase(Locale.ROOT).endsWith(NAME_EXT)) name = name.substring(0, name.length() - NAME_EXT.length());
            name = name.strip();
            return name.isEmpty() ? null : name;
        }
        return null;
    }
}
