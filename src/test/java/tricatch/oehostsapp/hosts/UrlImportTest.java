package tricatch.oehostsapp.hosts;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.*;

class UrlImportTest {

    private HttpServer server;

    @AfterEach
    void tearDown() {
        if (server != null) server.stop(0);
    }

    @Test
    void acceptsOnlyShareUrls() {
        UrlImport.Target t = UrlImport.parse("  http://192.168.0.10:36980/temp/0123456789abcdef/dev_api \n");
        assertNotNull(t);
        assertTrue(t.temporary());
        assertEquals("dev_api", t.slugName());
        assertEquals("192.168.0.10", t.uri().getHost());

        UrlImport.Target p = UrlImport.parse("http://127.0.0.1:36980/hosts/0123456789abcd-0123abcd");
        assertNotNull(p);
        assertFalse(p.temporary());
        assertNull(p.slugName());
        assertEquals("개발", UrlImport.parse("http://h:1/temp/abc/%EA%B0%9C%EB%B0%9C").slugName());
        assertEquals("개발", UrlImport.parse("http://h:1/temp/abc/개발").slugName());
        // shareSlug's placeholder for a name with nothing to keep.
        assertNull(UrlImport.parse("http://h:1/temp/abc/_").slugName());
        assertNull(UrlImport.parse("http://h:1/temp/abc/").slugName());

        for (String bad : new String[]{null, "", "not a url", "https://h:1/temp/abc", "ftp://h/temp/abc",
                "http://h:1/active-hosts", "http://h:1/ssl", "http://h:1/temp/", "http://h:1/temp//x",
                "http://h:1/temp/a/b/c", "http://h:1/temp/a?x=1", "http://u:p@h:1/temp/a", "http:///temp/a",
                "http://h:1/temp/a%2Fb", "http://h:1/temp/abc/%zz"}) {
            assertNull(UrlImport.parse(bad), bad);
        }
    }

    @Test
    void readsTheNameFromContentDisposition() {
        assertEquals("개발 서버 #1", UrlImport.nameFrom("inline; filename*=UTF-8''%EA%B0%9C%EB%B0%9C%20%EC%84%9C%EB%B2%84%20%231.oehosts"));
        assertEquals("a+b", UrlImport.nameFrom("inline; filename*=utf-8''a+b.oehosts"));
        assertEquals("dev", UrlImport.nameFrom("inline; filename*=UTF-8''dev"));
        assertNull(UrlImport.nameFrom(null));
        assertNull(UrlImport.nameFrom("inline"));
        assertNull(UrlImport.nameFrom("inline; filename*=ISO-8859-1''x"));
        assertNull(UrlImport.nameFrom("inline; filename*=UTF-8''.oehosts"));
        assertNull(UrlImport.nameFrom("inline; filename*=UTF-8''%zz"));
    }

    @Test
    void classifiesTheAnswers() throws Exception {
        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        reply("/temp/ok/x", 200, "text/plain; charset=utf-8", "1.1.1.1 a.test\n", "inline; filename*=UTF-8''dev%20api.oehosts", null);
        reply("/temp/noname/dev_api", 200, "text/plain; charset=utf-8", "1.1.1.1 a.test\n", null, null);
        reply("/temp/pending", 403, "text/plain", "wait\n", null, "pending");
        reply("/temp/denied", 403, "text/plain", "no\n", null, "denied");
        reply("/temp/html", 200, "text/html", "<html></html>", null, null);
        reply("/temp/moved", 302, "text/plain", "", null, null);
        reply("/temp/large", 200, "text/plain", "#".repeat(UrlImport.MAX_BYTES + 1), null, null);
        server.start();
        String base = "http://127.0.0.1:" + server.getAddress().getPort();

        UrlImport.Profile p = fetch(base + "/temp/ok/x");
        assertEquals("dev api", p.name());
        assertEquals("1.1.1.1 a.test\n", p.content());
        assertEquals("dev_api", fetch(base + "/temp/noname/dev_api").name());

        assertFailure(UrlImport.Failure.EXPIRED, base + "/temp/unknown");
        assertFailure(UrlImport.Failure.GONE, base + "/hosts/unknown");
        assertFailure(UrlImport.Failure.PENDING, base + "/temp/pending");
        assertFailure(UrlImport.Failure.DENIED, base + "/temp/denied");
        assertFailure(UrlImport.Failure.BAD_ANSWER, base + "/temp/html");
        assertFailure(UrlImport.Failure.BAD_ANSWER, base + "/temp/moved");
        assertFailure(UrlImport.Failure.TOO_LARGE, base + "/temp/large");

        int closed;
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            closed = ss.getLocalPort();
        }
        assertFailure(UrlImport.Failure.UNREACHABLE, "http://127.0.0.1:" + closed + "/temp/x");
    }

    private void reply(String path, int status, String type, String body, String disposition, String access) {
        server.createContext(path, ex -> {
            if (!ex.getRequestURI().getPath().equals(path)) {
                ex.sendResponseHeaders(404, -1);
                ex.close();
                return;
            }
            byte[] b = body.getBytes(StandardCharsets.UTF_8);
            ex.getResponseHeaders().set("Content-Type", type);
            if (disposition != null) ex.getResponseHeaders().set("Content-Disposition", disposition);
            if (access != null) ex.getResponseHeaders().set("X-OeHosts-Access", access);
            if (status == 302) ex.getResponseHeaders().set("Location", "/temp/ok/x");
            ex.sendResponseHeaders(status, b.length == 0 ? -1 : b.length);
            if (b.length > 0) ex.getResponseBody().write(b);
            ex.close();
        });
    }

    private static UrlImport.Profile fetch(String url) throws Exception {
        UrlImport.Target t = UrlImport.parse(url);
        assertNotNull(t, url);
        return UrlImport.fetch(UrlImport.client(), t);
    }

    private static void assertFailure(UrlImport.Failure expected, String url) {
        UrlImport.FailedException e = assertThrows(UrlImport.FailedException.class, () -> fetch(url));
        assertEquals(expected, e.failure, url);
    }
}
