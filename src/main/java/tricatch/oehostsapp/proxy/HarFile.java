package tricatch.oehostsapp.proxy;

import com.fasterxml.jackson.core.JsonEncoding;
import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonGenerator;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

/**
 * Writes captured requests as a HAR 1.2 file, which browsers' developer tools and Charles open. The
 * headers and bodies are the ones sent (after Rewrite), as the Network tab shows them, with every
 * cookie and token in them. What was not captured is left out and named in a {@code comment}; the
 * app sees no DNS, connect or TLS times, so those are missing.
 */
public final class HarFile {

    private static final JsonFactory JSON = new JsonFactory();

    private HarFile() {}

    public static void write(List<Captured> entries, String version, OutputStream to) throws IOException {
        try (JsonGenerator g = JSON.createGenerator(to, JsonEncoding.UTF8)) {
            g.useDefaultPrettyPrinter();
            g.writeStartObject();
            g.writeObjectFieldStart("log");
            g.writeStringField("version", "1.2");
            g.writeObjectFieldStart("creator");
            g.writeStringField("name", "oeHostsApp");
            g.writeStringField("version", version == null ? "" : version);
            g.writeEndObject();
            g.writeArrayFieldStart("entries");
            for (Captured x : entries) entry(g, x);
            g.writeEndArray();
            g.writeEndObject();
            g.writeEndObject();
        }
    }

    private static void entry(JsonGenerator g, Captured x) throws IOException {
        long end = Math.max(x.endedAt(), x.answeredAt());
        long wait = x.answeredAt() == 0 ? 0 : Math.max(0, x.answeredAt() - x.startedAt());
        long receive = x.endedAt() == 0 || x.answeredAt() == 0 ? 0 : Math.max(0, x.endedAt() - x.answeredAt());
        g.writeStartObject();
        g.writeStringField("startedDateTime", Instant.ofEpochMilli(x.startedAt()).toString());
        g.writeNumberField("time", end == 0 ? 0 : wait + receive);
        request(g, x);
        response(g, x);
        g.writeObjectFieldStart("cache");
        g.writeEndObject();
        g.writeObjectFieldStart("timings");
        g.writeNumberField("send", 0);
        g.writeNumberField("wait", wait);
        g.writeNumberField("receive", receive);
        g.writeEndObject();
        if (x.mocked()) g.writeStringField("comment", "Answered by a Rewrite rule, not by the server");
        g.writeEndObject();
    }

    private static void request(JsonGenerator g, Captured x) throws IOException {
        g.writeObjectFieldStart("request");
        g.writeStringField("method", x.method());
        g.writeStringField("url", x.url());
        g.writeStringField("httpVersion", part(x.request(), 2));
        g.writeArrayFieldStart("cookies");
        for (String[] h : Captured.headers(x.request())) {
            if (!h[0].equalsIgnoreCase("Cookie")) continue;
            for (String c : h[1].split(";")) if (!c.isBlank()) cookie(g, c);
        }
        g.writeEndArray();
        headers(g, x.request());
        g.writeArrayFieldStart("queryString");
        int q = x.url().indexOf('?');
        if (q >= 0) {
            String query = x.url().substring(q + 1);
            int hash = query.indexOf('#');
            for (String kv : (hash < 0 ? query : query.substring(0, hash)).split("&")) {
                if (kv.isEmpty()) continue;
                String[] p = kv.split("=", 2);
                pair(g, decode(p[0]), p.length > 1 ? decode(p[1]) : "");
            }
        }
        g.writeEndArray();
        byte[] body = x.requestBody();
        if (body != null && body.length > 0) {
            g.writeObjectFieldStart("postData");
            g.writeStringField("mimeType", type(x.request()));
            String text = ProxyMonitor.bodyText(body, x.request());
            // HAR has no encoding for a request body: one that is not text is only named.
            g.writeStringField("text", text == null ? "" : text);
            if (text == null) g.writeStringField("comment", "Not text, left out");
            g.writeEndObject();
        }
        g.writeNumberField("headersSize", -1);
        g.writeNumberField("bodySize", x.requestMissing() != null ? -1 : body == null ? 0 : body.length);
        comment(g, x.requestMissing());
        g.writeEndObject();
    }

    private static void response(JsonGenerator g, Captured x) throws IOException {
        List<String> head = x.response();
        g.writeObjectFieldStart("response");
        g.writeNumberField("status", x.status() == null ? 0 : x.status());
        String[] line = head.isEmpty() ? new String[0] : head.get(0).split(" ", 3);
        g.writeStringField("statusText", line.length > 2 ? line[2] : "");
        g.writeStringField("httpVersion", line.length > 0 ? line[0] : "");
        g.writeArrayFieldStart("cookies");
        for (String[] h : Captured.headers(head)) {
            if (h[0].equalsIgnoreCase("Set-Cookie")) cookie(g, h[1].split(";", 2)[0]);
        }
        g.writeEndArray();
        headers(g, head);
        byte[] body = x.responseBody();
        g.writeObjectFieldStart("content");
        if (body == null || body.length == 0) {
            g.writeNumberField("size", 0);
            g.writeStringField("mimeType", type(head));
        } else {
            byte[] data = ProxyMonitor.decoded(body, head);
            String text = ProxyMonitor.bodyText(body, head);
            // A coding this app cannot undo: the bytes as they came.
            byte[] shown = data == null ? body : data;
            g.writeNumberField("size", shown.length);
            g.writeStringField("mimeType", type(head));
            g.writeStringField("text", text != null ? text : Base64.getEncoder().encodeToString(shown));
            if (text == null) g.writeStringField("encoding", "base64");
            if (data == null) g.writeStringField("comment", "Still compressed as sent (Content-Encoding)");
        }
        g.writeEndObject();
        String location = head.isEmpty() ? null : ProxyMonitor.header(head, "Location");
        g.writeStringField("redirectURL", location == null ? "" : location);
        g.writeNumberField("headersSize", -1);
        g.writeNumberField("bodySize", x.responseMissing() != null ? -1 : body == null ? 0 : body.length);
        comment(g, x.responseMissing());
        g.writeEndObject();
    }

    private static void comment(JsonGenerator g, Captured.Missing why) throws IOException {
        if (why == null) return;
        g.writeStringField("comment", "The body was not kept" + switch (why) {
            case TOO_LARGE -> ": too large";
            case DROPPED -> ": dropped to save memory";
            case NOT_CAPTURED -> "";
        });
    }

    private static void headers(JsonGenerator g, List<String> lines) throws IOException {
        g.writeArrayFieldStart("headers");
        for (String[] h : Captured.headers(lines)) pair(g, h[0], h[1]);
        g.writeEndArray();
    }

    private static void cookie(JsonGenerator g, String nameValue) throws IOException {
        String[] p = nameValue.strip().split("=", 2);
        pair(g, p[0], p.length > 1 ? p[1] : "");
    }

    private static void pair(JsonGenerator g, String name, String value) throws IOException {
        g.writeStartObject();
        g.writeStringField("name", name);
        g.writeStringField("value", value);
        g.writeEndObject();
    }

    private static String type(List<String> head) {
        String t = head.isEmpty() ? null : ProxyMonitor.header(head, "Content-Type");
        return t == null ? "" : t;
    }

    private static String part(List<String> head, int i) {
        String[] p = head.isEmpty() ? new String[0] : head.get(0).split(" ");
        return p.length > i ? p[i] : "HTTP/1.1";
    }

    private static String decode(String s) {
        try {
            return URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return s;
        }
    }
}
