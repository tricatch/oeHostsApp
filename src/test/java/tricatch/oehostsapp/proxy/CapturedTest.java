package tricatch.oehostsapp.proxy;

import tricatch.oehostsapp.proxy.CurlCommand.Shell;
import tricatch.oehostsapp.store.Store;

import com.fasterxml.jackson.databind.JsonNode;
import io.airlift.compress.zstd.ZstdOutputStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/** What is done with a captured request: bodies decoded, copied as curl, saved as HAR, sent again. */
class CapturedTest {

    private static final String JSON = "{\"msg\":\"안녕하세요\",\"n\":[1,2,3],\"pad\":\"" + "abc".repeat(60) + "\"}";
    /** {@link #JSON} as the brotli command line tool packs it. */
    private static final String BROTLI = "oQgHwG+kFmvOcCd4Pm6SP65tuCa1MZ3nbaLQ+5VOX0kiYhCw14GyL4Ds6zft/37J+MqzoVDBMRVLsT2FJkpBFCcI";

    // ── Bodies ──────────────────────────────────────────────────

    @Test
    void brotliAndZstdBodiesAreShownAsText() throws Exception {
        byte[] br = Base64.getDecoder().decode(BROTLI);
        assertEquals(JSON, ProxyMonitor.bodyText(br, encoded("br")));
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (ZstdOutputStream z = new ZstdOutputStream(packed)) {
            z.write(bytes(JSON));
        }
        assertEquals(JSON, ProxyMonitor.bodyText(packed.toByteArray(), encoded("zstd")));
        // Broken, cut short, or another coding: not text, and no exception.
        assertNull(ProxyMonitor.bodyText(bytes("not brotli at all"), encoded("br")));
        assertNull(ProxyMonitor.bodyText(bytes("not zstd at all"), encoded("zstd")));
        assertNull(ProxyMonitor.bodyText(java.util.Arrays.copyOf(br, br.length / 2), encoded("br")));
        assertNull(ProxyMonitor.bodyText(java.util.Arrays.copyOf(packed.toByteArray(), packed.size() / 2), encoded("zstd")));
        assertNull(ProxyMonitor.bodyText(br, encoded("dcb")));
    }

    @Test
    void aSmallBodyThatUnpacksHugeIsRefused() throws Exception {
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (ZstdOutputStream z = new ZstdOutputStream(packed)) {
            byte[] mb = new byte[1024 * 1024];
            for (int i = 0; i < 9; i++) z.write(mb);
        }
        assertNull(ProxyMonitor.decoded(packed.toByteArray(), encoded("zstd")));
    }

    @Test
    void theSentenceInPlaceOfALargeBodyIsNotABody() {
        assertTrue(ProxyMonitor.isTooLargeNotice(bytes("Request body exceeds 1MB and is not supported for display.")));
        assertTrue(ProxyMonitor.isTooLargeNotice(bytes("Response body exceeds 1MB and is not supported for display.")));
        assertFalse(ProxyMonitor.isTooLargeNotice(bytes("Request body")));
        assertFalse(ProxyMonitor.isTooLargeNotice(null));
    }

    @Test
    void aBodyThatWasAnnouncedButIsNotThereIsMissing() {
        List<String> post = List.of("POST / HTTP/1.1", "Content-Length: 5");
        assertNull(Captured.missing(bytes("12345"), post, false, false));
        assertEquals(Captured.Missing.NOT_CAPTURED, Captured.missing(null, post, false, false));
        assertEquals(Captured.Missing.DROPPED, Captured.missing(null, post, false, true));
        assertEquals(Captured.Missing.TOO_LARGE, Captured.missing(null, post, true, false));
        assertNull(Captured.missing(null, List.of("POST / HTTP/1.1", "Content-Length: 0"), false, true));
        assertNull(Captured.missing(null, List.of("GET / HTTP/1.1"), false, true));
    }

    // ── curl ────────────────────────────────────────────────────

    @Test
    void curlForBash() {
        Captured x = request("POST", "https://api.example.test/v1?a=1&b=[2]", """
                it's {"a":"b"}""", "Host: api.example.test", "Content-Type: application/json", "Accept-Encoding: gzip, br",
                "Content-Length: 14", "Connection: keep-alive", "X-Empty:", "Cookie: s=1");
        assertEquals("""
                curl 'https://api.example.test/v1?a=1&b=[2]' \\
                  --globoff \\
                  --resolve 'api.example.test:443:10.0.0.5' \\
                  -H 'Content-Type: application/json' \\
                  --compressed \\
                  -H 'X-Empty;' \\
                  -H 'Cookie: s=1' \\
                  --data-raw 'it'\\''s {"a":"b"}'""", CurlCommand.of(x, Shell.BASH, "10.0.0.5", null, true));
    }

    @Test
    void curlKeepsTheMethodAndNamesOtherHosts() {
        assertEquals("curl 'http://a_b.test:8080/'", CurlCommand.of(request("GET", "http://a_b.test:8080/", null, "Host: a_b.test:8080"), Shell.BASH, null, null, true));
        assertEquals("curl 'https://a.test/' \\\n  -X 'DELETE'", CurlCommand.of(request("DELETE", "https://a.test/", null, "Host: a.test"), Shell.BASH, null, null, true));
        assertEquals("curl 'https://a.test/' \\\n  --head", CurlCommand.of(request("HEAD", "https://a.test/", null, "Host: a.test"), Shell.BASH, null, null, true));
        assertTrue(CurlCommand.of(request("GET", "http://a_b.test:8080/", null), Shell.BASH, "127.0.0.1", null, true).contains("--resolve 'a_b.test:8080:127.0.0.1'"));
    }

    @Test
    void optionsGoThroughStandardInputWhereArgumentsAreNotSafe() {
        Captured x = request("PUT", "https://a.test/", "{\"q\":\"한 'x' \\\\\",\n\t1}", "Host: a.test", "Accept-Encoding: br");
        String config = """
                url = "https://a.test/"
                request = "PUT"
                compressed
                header = "Content-Type:"
                data-raw = "{\\"q\\":\\"한 'x' \\\\\\\\\\",\\n\\t1}"
                """;
        assertEquals("curl -K - <<'EOF'\n" + config + "EOF", CurlCommand.of(x, Shell.BASH, null, null, true));
        assertEquals("& { $OutputEncoding = [Text.UTF8Encoding]::new($false); @'\n" + config + "'@ | curl.exe -K - }",
                CurlCommand.of(x, Shell.POWERSHELL, null, null, true));
    }

    @Test
    void aCommandToTheReverseProxyNamesTheCa() {
        Path ca = Path.of("root-ca", "ca.cer");
        Captured x = request("GET", "https://a.test/", null, "Host: a.test");
        assertTrue(CurlCommand.of(x, Shell.BASH, "127.0.0.1", ca, true).contains("--cacert '"));
        // Any certificate goes: none to name.
        assertEquals("curl 'https://a.test/' \\\n  --resolve 'a.test:443:127.0.0.1' \\\n  -k", CurlCommand.of(x, Shell.BASH, "127.0.0.1", ca, false));
        assertTrue(CurlCommand.of(x, Shell.POWERSHELL, null, null, false).contains("\ninsecure\n"));
        assertFalse(CurlCommand.of(x, Shell.BASH, "10.0.0.5", ca, true).contains("cacert"));
        assertFalse(CurlCommand.of(x, Shell.BASH, null, ca, true).contains("cacert"));
        assertFalse(CurlCommand.of(request("GET", "http://a.test/", null), Shell.BASH, "127.0.0.1", ca, true).contains("cacert"));
    }

    @Test
    void aBodyThatCannotGoIntoACommandGivesNone() {
        Captured binary = new Captured(false, "POST", "https://a.test/", List.of("POST / HTTP/1.1", "Content-Type: image/png"),
                null, new byte[]{1, 0, 2}, null, null, List.of(), null, null, false, 1, 0, 0);
        assertNull(CurlCommand.of(binary, Shell.BASH, null, null, true));
    }

    // ── HAR ─────────────────────────────────────────────────────

    @Test
    void harHoldsTheRequestAndTheDecodedResponse() throws Exception {
        Captured x = new Captured(false, "GET", "https://a.test/p?q=%ED%95%9C&r", List.of("GET /p?q=%ED%95%9C&r HTTP/1.1", "Cookie: a=1; b=2=3"),
                null, null, null, 200, List.of("HTTP/1.1 200 Very OK", "Content-Type: application/json", "Content-Encoding: br", "Set-Cookie: s=9; Path=/"),
                Base64.getDecoder().decode(BROTLI), null, false, 1_000, 1_250, 0);
        Captured png = new Captured(true, "GET", "http://a.test/i", List.of("GET http://a.test/i HTTP/1.1"), null, null, null,
                200, List.of("HTTP/1.1 200 OK", "Content-Type: image/png"), new byte[]{1, 2, 3}, null, false, 1_000, 1_100, 1_150);
        Captured open = new Captured(false, "POST", "https://a.test/", List.of("POST / HTTP/1.1"), null, null, Captured.Missing.TOO_LARGE,
                null, List.of(), null, null, false, 1_000, 0, 0);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        HarFile.write(List.of(x, png, open), "1.0", out);
        JsonNode log = Store.MAPPER.readTree(out.toByteArray()).get("log");
        assertEquals("1.2", log.get("version").asText());
        JsonNode e = log.get("entries").get(0);
        assertEquals("1970-01-01T00:00:01Z", e.get("startedDateTime").asText());
        assertEquals(250, e.get("time").asInt());
        assertEquals("한", e.at("/request/queryString/0/value").asText());
        assertEquals("2=3", e.at("/request/cookies/1/value").asText());
        assertEquals("Very OK", e.at("/response/statusText").asText());
        assertEquals(JSON, e.at("/response/content/text").asText());
        assertEquals("s", e.at("/response/cookies/0/name").asText());
        assertEquals("base64", log.at("/entries/1/response/content/encoding").asText());
        assertEquals("AQID", log.at("/entries/1/response/content/text").asText());
        assertEquals(150, log.at("/entries/1/time").asInt());
        assertEquals(0, log.at("/entries/2/response/status").asInt());
        assertEquals("The body was not kept: too large", log.at("/entries/2/request/comment").asText());
    }

    // ── Sending again ───────────────────────────────────────────

    @Test
    void theRequestIsSentAsItWasReceived() {
        List<String> received = List.of("GET /a HTTP/1.1", "Host: a.test", "Connection: keep-alive", "X-Old: 1", "X-Two: a", "X-Two: b");
        Captured x = new Captured(false, "GET", "https://a.test/a", List.of("GET /a HTTP/1.1", "Host: a.test", "X-Old: rewritten"), received,
                null, null, null, List.of(), null, null, false, 1, 0, 0);
        assertEquals("GET /a HTTP/1.1\r\nHost: a.test\r\nX-Old: 1\r\nX-Two: a\r\nX-Two: b\r\nConnection: close\r\n\r\n",
                new String(Resend.bytes(x), StandardCharsets.UTF_8));
        // A body: a chunked one gets a length.
        Captured post = request("POST", "https://a.test/", "한", "Host: a.test", "Transfer-Encoding: chunked", "Expect: 100-continue");
        assertEquals("POST / HTTP/1.1\r\nHost: a.test\r\nContent-Length: 3\r\nConnection: close\r\n\r\n한",
                new String(Resend.bytes(post), StandardCharsets.UTF_8));
        // With a body its headers are the sent ones, but the URL stays the received one: the rules change it again.
        Captured rewritten = new Captured(false, "POST", "https://a.test/v2?x=1", List.of("POST /v2?x=1 HTTP/1.1", "Host: a.test"),
                List.of("POST /v1 HTTP/1.1", "Host: a.test"), "b".getBytes(StandardCharsets.UTF_8), null, null, List.of(), null, null, false, 1, 0, 0);
        assertTrue(new String(Resend.bytes(rewritten), StandardCharsets.UTF_8).startsWith("POST /v1 HTTP/1.1\r\n"));
        assertTrue(post.changesData());
        assertFalse(x.changesData());
    }

    @Test
    void theAnswerIsReadToItsEndAndNoFurther() throws Exception {
        String next = "NEXT";
        for (String answer : List.of(
                "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok",
                "HTTP/1.1 103 Early Hints\r\nLink: x\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok",
                "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n2;x=1\r\nok\r\n0\r\nT: 1\r\n\r\n",
                "HTTP/1.1 304 Not Modified\r\nContent-Length: 9\r\n\r\n")) {
            var in = new java.io.ByteArrayInputStream(bytes(answer + next));
            Resend.readAnswer(in, false);
            assertEquals(next, new String(in.readAllBytes(), StandardCharsets.UTF_8), answer);
        }
        // Cut short after it began is an answer; nothing at all is not.
        Resend.readAnswer(new java.io.ByteArrayInputStream(bytes("HTTP/1.1 200 OK\r\nContent-Length: 9\r\n\r\nok")), false);
        assertThrows(java.io.IOException.class, () -> Resend.readAnswer(new java.io.ByteArrayInputStream(new byte[0]), false));
    }

    @Test
    @org.junit.jupiter.api.Timeout(30)
    void aPlainRequestIsSentThroughTheProxyService(@TempDir Path dir) throws Exception {
        InetAddress lo = InetAddress.getLoopbackAddress();
        try (ServerSocket server = new ServerSocket(0, 5, lo); ServerSocket free = new ServerSocket(0, 5, lo)) {
            CompletableFuture<String> got = CompletableFuture.supplyAsync(() -> {
                try (Socket c = server.accept()) {
                    StringBuilder b = new StringBuilder();
                    while (b.indexOf("\r\n\r\nhi") < 0) b.append((char) c.getInputStream().read());
                    c.getOutputStream().write(bytes("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"));
                    return b.toString();
                } catch (Exception e) {
                    return e.toString();
                }
            });
            Store s = Store.open(dir.resolve("data.json"));
            s.data.settings.fwdproxy.port = free.getLocalPort();
            free.close();
            ForwardProxy.start(s);
            String url = "http://127.0.0.1:" + server.getLocalPort() + "/x?y=1";
            Resend.send(new Captured(true, "POST", url, List.of("POST " + url + " HTTP/1.1", "Host: 127.0.0.1:" + server.getLocalPort(),
                    "X-A: 1", "Content-Length: 2"), null, bytes("hi"), null, null, List.of(), null, null, false, 1, 0, 0));
            String request = got.get(10, TimeUnit.SECONDS);
            assertTrue(request.startsWith("POST /x?y=1 HTTP/1.1\r\n"), request);
            assertTrue(request.contains("X-A: 1"), request);
        } finally {
            ForwardProxy.stop();
        }
    }

    // ── Helpers ─────────────────────────────────────────────────

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static List<String> encoded(String coding) {
        return List.of("HTTP/1.1 200 OK", "Content-Type: application/json", "Content-Encoding: " + coding);
    }

    private static Captured request(String method, String url, String body, String... headers) {
        List<String> head = new java.util.ArrayList<>(List.of(method + " / HTTP/1.1"));
        head.addAll(List.of(headers));
        return new Captured(false, method, url, head, null, body == null ? null : bytes(body), null,
                null, List.of(), null, null, false, 1, 0, 0);
    }
}
