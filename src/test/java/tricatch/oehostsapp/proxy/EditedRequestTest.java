package tricatch.oehostsapp.proxy;

import tricatch.oehostsapp.proxy.EditedRequest.Code;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class EditedRequestTest {

    private static Captured request(boolean forward, String url, List<String> lines, List<String> original, byte[] body) {
        return new Captured(forward, lines.get(0).split(" ")[0], url, lines, original, body, null, null, List.of(), null, null, false, 1, 0, 0);
    }

    private static Captured post(byte[] body, String... headers) {
        List<String> lines = new java.util.ArrayList<>(List.of("POST /a HTTP/1.1", "Host: a.test"));
        lines.addAll(List.of(headers));
        return request(false, "https://a.test/a", lines, null, body);
    }

    private static byte[] utf8(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static String sent(EditedRequest r) {
        assertNull(r.problem());
        return new String(Resend.bytes(r.toSend()), StandardCharsets.UTF_8);
    }

    @Test
    void unchangedItIsTheRequestThatWasReceived() {
        List<String> received = List.of("GET /v1?x=1 HTTP/1.1", "Host: a.test", "Connection: keep-alive", "X-Two: a", "X-Two: b");
        EditedRequest r = EditedRequest.of(request(false, "https://a.test/v2", List.of("GET /v2 HTTP/1.1", "Host: a.test", "X-Two: rewritten"), received, null));
        assertEquals("https://a.test/v1?x=1", r.url());
        assertEquals("X-Two: a\nX-Two: b\n", r.headers());
        assertEquals("GET /v1?x=1 HTTP/1.1\r\nHost: a.test\r\nX-Two: a\r\nX-Two: b\r\nConnection: close\r\n\r\n", sent(r));
        assertEquals("a.test", r.decryptedHost());
    }

    @Test
    void editedPartsAreSent() {
        EditedRequest r = EditedRequest.of(post(utf8("{}"), "Content-Type: application/json", "Content-Length: 2", "X-A: 1"));
        assertEquals("Content-Type: application/json\nX-A: 1\n", r.headers());
        assertEquals("PUT /b?q=%ED%95%9C%20x HTTP/1.1\r\nHost: b.test\r\nX-B: 2\r\nContent-Length: 3\r\nConnection: close\r\n\r\n한",
                sent(r.with("PUT", "https://b.test/b?q=한 x#top", "# X-A: 1\nX-B: 2\n\n", "한")));
        // Emptied: a POST says that it has no body, a GET says nothing.
        assertTrue(sent(r.with("POST", r.url(), "", "")).contains("\r\nContent-Length: 0\r\n"));
        assertFalse(sent(r.with("GET", r.url(), "", "")).contains("Content-Length"));
    }

    @Test
    void plainHttpGoesToTheProxyServiceWithTheWholeUrl() {
        EditedRequest r = EditedRequest.of(request(true, "http://a.test:8080/x", List.of("GET http://a.test:8080/x HTTP/1.1", "Host: a.test:8080"), null, null));
        assertNull(r.decryptedHost());
        assertTrue(r.toSend().forward());
        assertTrue(sent(r).startsWith("GET http://a.test:8080/x HTTP/1.1\r\nHost: a.test:8080\r\n"));
        assertTrue(sent(r.with("GET", "http://a.test?q", "", "")).startsWith("GET http://a.test/?q HTTP/1.1\r\n"));
        assertFalse(r.with("GET", "https://a.test/", "", "").toSend().forward());
    }

    @Test
    void aCompressedBodyIsEditedAndSentPlain() throws Exception {
        ByteArrayOutputStream packed = new ByteArrayOutputStream();
        try (GZIPOutputStream z = new GZIPOutputStream(packed)) {
            z.write(utf8("a=1"));
        }
        EditedRequest r = EditedRequest.of(post(packed.toByteArray(), "Content-Type: text/plain", "Content-Encoding: gzip"));
        assertEquals("a=1", r.body());
        assertEquals("Content-Type: text/plain\n", r.headers());
        assertTrue(sent(r).endsWith("Content-Length: 3\r\nConnection: close\r\n\r\na=1"));
    }

    @Test
    void lineEndsAndCharsetStayAsTheyWere() {
        EditedRequest r = EditedRequest.of(post(utf8("a\r\nb\r\n"), "Content-Type: text/plain"));
        assertEquals("a\nb\n", r.body());
        assertArrayEquals(utf8("a\r\nb\r\nc"), r.with("POST", r.url(), r.headers(), "a\nb\nc").toSend().requestBody());

        Charset euc = Charset.forName("EUC-KR");
        EditedRequest k = EditedRequest.of(post("한".getBytes(euc), "Content-Type: text/plain; charset=euc-kr"));
        assertEquals("한", k.body());
        assertArrayEquals("글".getBytes(euc), k.with("POST", k.url(), k.headers(), "글").toSend().requestBody());
        assertEquals(new EditedRequest.Problem(Code.CHARSET, "EUC-KR"), k.with("POST", k.url(), k.headers(), "😀").problem());
    }

    @Test
    void aBodyTextCannotHoldIsSentUnchanged() {
        for (Captured x : List.of(post(new byte[]{1, 0, 2}, "Content-Type: image/png"),
                post(new byte[]{'a', (byte) 0xff}, "Content-Type: text/plain"),
                post(utf8("a\r\nb\nc"), "Content-Type: text/plain"),
                post(utf8("not gzip"), "Content-Type: text/plain", "Content-Encoding: gzip"))) {
            EditedRequest r = EditedRequest.of(x);
            assertSame(x.requestBody(), r.kept());
            assertSame(x.requestBody(), r.with("PUT", r.url(), r.headers(), "ignored").toSend().requestBody());
        }
        assertTrue(EditedRequest.of(post(utf8("x"), "Content-Type: text/plain", "Content-Encoding: gzip")).headers().contains("gzip"));
    }

    @Test
    void saysWhatCannotBeSent() {
        EditedRequest r = EditedRequest.of(post(null));
        for (String m : List.of("", "G T", "CONNECT")) assertEquals(Code.METHOD, r.with(m, r.url(), "", "").problem().code(), m);
        for (String u : List.of("", "a.test/", "ftp://a.test/", "https://", "https:///x", "https://a b/", "https://a.test:x/", "http://a.test:0/", "https://a.test/\u0001x")) {
            assertEquals(Code.URL, r.with("GET", u, "", "").problem().code(), u);
        }
        assertEquals(Code.PORT, r.with("GET", "https://a.test:8443/", "", "").problem().code());
        assertNull(r.with("GET", "https://a.test:443/", "", "").problem());
        assertEquals(new EditedRequest.Problem(Code.HEADER, "2"), r.with("GET", r.url(), "A: 1\nno colon\n", "").problem());
        assertEquals(Code.HEADER, r.with("GET", r.url(), "bad name: 1", "").problem().code());
        assertEquals(new EditedRequest.Problem(Code.AUTOMATIC, "host"), r.with("GET", r.url(), "host: b.test", "").problem());
        assertEquals(Code.AUTOMATIC, r.with("GET", r.url(), "Content-Length: 5", "").problem().code());
        assertNull(r.with("GET", r.url(), "# Host: x\n\nX-Empty:\nX-Han: 한", "").problem());
    }
}
