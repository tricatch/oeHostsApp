package tricatch.oehostsapp.proxy;

import tricatch.oehostsapp.store.Store;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tricatch.oe.proxy.ReverseProxyServer;
import tricatch.oe.proxy.spi.DefaultRoute;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class ExternalProxyTest {

    @TempDir
    Path dir;

    private FakeProxy company;
    private tricatch.oehostsapp.Listeners.Subscription capture;

    @AfterEach
    void tearDown() throws Exception {
        if (capture != null) capture.close();
        ForwardProxy.stop();
        SslProxy.setProxyRunning(null);
        SslProxy.clearRecent();
        ReverseProxyServer.setDefaultRouteResolver(null);
        ExternalProxy.attach(null);
        DevDns.attach(null);
        if (company != null) company.close();
    }

    private Store store(String server, String bypass) throws Exception {
        Store s = Store.open(dir.resolve("data.json"));
        s.data.settings.externalProxy.enabled = true;
        s.data.settings.externalProxy.server = server;
        s.data.settings.externalProxy.bypass = bypass;
        s.data.settings.fwdproxy.port = freePort();
        s.save();
        return s;
    }

    private static void profile(Store s, String line) throws Exception {
        Store.Item hosts = s.create(Store.Kind.HOSTS, "en");
        s.updateContent(Store.Kind.HOSTS, hosts.id, line + "\n");
        s.toggleSelected(Store.Kind.HOSTS, hosts.id);
    }

    @Test
    void readsTheAddress() {
        for (String ok : List.of("proxy.company.com:8080", " http://proxy.company.com:8080/ ", "HTTP://proxy.company.com:8080")) {
            assertEquals(InetSocketAddress.createUnresolved("proxy.company.com", 8080), ExternalProxy.parseServer(ok), ok);
        }
        assertEquals("[2001:db8::1]:3128", ExternalProxy.describe(ExternalProxy.parseServer("[2001:db8::1]:3128")));
        assertNotNull(ExternalProxy.parseServer("10.0.0.1:3128"));
        for (String bad : List.of("", "proxy.company.com", "proxy.company.com:", "proxy:0", "proxy:65536", ":8080", "10.0.0.999:80",
                "https://proxy:443", "user:pw@proxy:8080", "socks5://proxy:1080", "proxy:8080/path", "a b:80", "2001:db8::1:80:x", "[proxy]:80")) {
            assertNull(ExternalProxy.parseServer(bad), bad);
            assertEquals(ExternalProxy.Problem.FORMAT, ExternalProxy.problem(bad, 36980), bad);
        }
    }

    @Test
    void refusesTheAppItself() throws Exception {
        int https = ReverseProxyServer.getConfig().getHttps().getPort();
        for (String self : List.of("127.0.0.1:36980", "localhost:36980", "127.0.0.2:36980", "[::1]:36980", "0.0.0.0:36980", "127.0.0.1:" + https)) {
            assertEquals(ExternalProxy.Problem.SELF, ExternalProxy.problem(self, 36980), self);
        }
        assertNull(ExternalProxy.problem("127.0.0.1:8888", 36980), "another proxy on this PC");
        assertNull(ExternalProxy.problem("proxy.company.com:36980", 36980));
        assertEquals(ExternalProxy.Problem.FORMAT, ExternalProxy.problem("127.1:36980", 36980));
        String pc = java.net.InetAddress.getLocalHost().getHostName();
        assertTrue(ExternalProxy.leadsHere(pc + ":36980", 36980), pc);
        assertFalse(ExternalProxy.leadsHere(pc + ":8888", 36980), "another proxy on this PC");
        assertFalse(ExternalProxy.leadsHere("nowhere.invalid:36980", 36980));
    }

    @Test
    void decidesByTheHost() throws Exception {
        Store s = store("proxy.company.com:8080", "# ours\n*.company.com\n!www.company.com\n203.0.113.10\n");
        profile(s, "93.184.216.34 mapped.example.test");
        ForwardProxy.start(s);
        for (String direct : List.of("localhost", "app.localhost", "127.0.0.1", "10.1.2.3", "172.16.0.1", "192.168.0.10", "169.254.1.1",
                "::1", "[fe80::1]", "fd00::1", "devserver", "company.com", "API.company.com", "api.company.com.", "my_api.company.com", "203.0.113.10")) {
            assertNull(ExternalProxy.forHost(direct), direct);
            assertNull(ExternalProxy.forBackend(direct), direct);
        }
        for (String out : List.of("example.com", "www.company.com", "203.0.113.11", "172.32.0.1", "2001:db8::1", "notcompany.com")) {
            assertEquals(InetSocketAddress.createUnresolved("proxy.company.com", 8080), ExternalProxy.forHost(out), out);
        }
        // A profile gives the proxy service the address, but a vhost's backend does not use profiles.
        assertNull(ExternalProxy.forHost("mapped.example.test"));
        assertNotNull(ExternalProxy.forBackend("mapped.example.test"));
        assertNotNull(ReverseProxyServer.getUpstreamProxyResolver().resolve("example.com", 443));

        // The development DNS gives the address of every name, and of no IP address.
        s.data.launcher.proxyServer = true;
        s.data.launcher.devDns = true;
        s.data.launcher.devDnsServer = "127.0.0.1:1";
        s.save();
        assertNull(ExternalProxy.forHost("example.com"));
        assertNotNull(ExternalProxy.forHost("203.0.113.11"));
        assertNotNull(ExternalProxy.forBackend("example.com"));

        s.data.settings.externalProxy.enabled = false;
        s.save();
        assertNull(ExternalProxy.forBackend("example.com"));
    }

    @Test
    void checksTheExceptionList() {
        assertEquals(List.of(), HostList.problems("*.a.test\n!b.a.test\n# c\n\n10.0.0.1\n2001:db8::1"));
        assertEquals(List.of(1, 3), HostList.problems("a b\nok.test\n10.0.0.999"));
    }

    @Test
    void aDecryptedDomainGoesToTheReverseProxyAndItsRouteNamesTheProxy() throws Exception {
        Store s = store("proxy.company.com:8080", "in.example.test");
        s.data.settings.sslProxy.enabled = true;
        s.data.settings.sslProxy.domains = "*.example.test";
        profile(s, "10.1.2.3 mapped.example.test");
        ForwardProxy.start(s);
        var resolver = ReverseProxyServer.getDefaultRouteResolver();
        assertEquals(new DefaultRoute("out.example.test", 443, SslProxy.READ_TIMEOUT_MS,
                InetSocketAddress.createUnresolved("proxy.company.com", 8080)), resolver.resolve("out.example.test"));
        assertEquals(new DefaultRoute("in.example.test", 443, SslProxy.READ_TIMEOUT_MS), resolver.resolve("in.example.test"));
        assertEquals(new DefaultRoute("10.1.2.3", 443, SslProxy.READ_TIMEOUT_MS), resolver.resolve("mapped.example.test"));
    }

    @Test
    void relaysThroughTheProxyByName_andTheNetworkTabSeesIt() throws Exception {
        company = new FakeProxy();
        // A name, not an address: LittleProxy resolves the external proxy's own name.
        Store s = store("localhost:" + company.port(), "");
        ForwardProxy.start(s);
        List<ForwardMonitor.Exchange> seen = new CopyOnWriteArrayList<>();
        capture = ForwardMonitor.start(seen::add);

        // These names exist in no DNS: only the external proxy is given them.
        String http = exchange("GET http://site.example.invalid/a?b=1 HTTP/1.1\r\nHost: site.example.invalid\r\nConnection: close\r\n\r\n", null);
        assertTrue(http.contains(" 200 ") && http.endsWith("company"), http);
        String tunnel = exchange("CONNECT secure.example.invalid:443 HTTP/1.1\r\nHost: secure.example.invalid:443\r\n\r\n", "ping");
        assertTrue(tunnel.endsWith("company"), tunnel);
        assertEquals(List.of("GET http://site.example.invalid/a?b=1 HTTP/1.1", "CONNECT secure.example.invalid:443 HTTP/1.1"), company.asked);

        for (int i = 0; i < 50 && seen.stream().noneMatch(ForwardMonitor.Exchange::tunnel); i++) Thread.sleep(50);
        ForwardMonitor.Exchange t = seen.stream().filter(ForwardMonitor.Exchange::tunnel).findFirst().orElseThrow();
        assertNull(t.failure());
    }

    @Test
    void neverConnectsDirectlyWhenTheProxyFails() throws Exception {
        try (ServerSocket site = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Store s = store("127.0.0.1:" + freePort(), "");
            ForwardProxy.start(s);
            String r = exchange("CONNECT site.example.invalid:443 HTTP/1.1\r\nHost: x\r\n\r\n", null);
            assertTrue(r.contains(" 502 "), r);
            // A private address is still connected to directly.
            String own = exchange("CONNECT 127.0.0.1:" + site.getLocalPort() + " HTTP/1.1\r\nHost: x\r\n\r\n", "");
            assertTrue(own.contains(" 200 "), own);
        }
    }

    @Test
    void onlyAChangeRestartsTheService() throws Exception {
        company = new FakeProxy();
        Store s = store("127.0.0.1:" + company.port(), "a.test");
        ForwardProxy.start(s);
        int[] changes = {0};
        try (var sub = ForwardProxy.onChange(() -> changes[0]++)) {
            var before = ExternalProxy.effective();
            s.data.settings.externalProxy.bypass = "# same\na.test\n";
            s.save();
            ExternalProxy.apply(before);
            assertEquals(0, changes[0]);
            s.data.settings.externalProxy.enabled = false;
            s.save();
            ExternalProxy.apply(before);
            assertTrue(changes[0] > 0);
        }
    }

    /** Sends {@code head} to the proxy service and, after a 200, {@code then}; returns all that came back. */
    private static String exchange(String head, String then) throws Exception {
        try (Socket c = new Socket("127.0.0.1", ForwardProxy.port())) {
            c.setSoTimeout(8000);
            c.getOutputStream().write(head.getBytes(StandardCharsets.US_ASCII));
            String answer = head(c.getInputStream());
            if (then == null) {
                // The service may keep the connection open: read the body by its length.
                var length = java.util.regex.Pattern.compile("(?i)content-length: (\\d+)").matcher(answer);
                int n = length.find() ? Integer.parseInt(length.group(1)) : 0;
                return answer + new String(c.getInputStream().readNBytes(n), StandardCharsets.UTF_8);
            }
            if (then.isEmpty()) return answer;
            c.getOutputStream().write(then.getBytes(StandardCharsets.US_ASCII));
            return answer + new String(c.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
        }
    }

    private static String head(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.read()) >= 0; ) {
            b.append((char) c);
            if (b.length() >= 4 && b.substring(b.length() - 4).equals("\r\n\r\n")) break;
        }
        return b.toString();
    }

    private static int freePort() throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return ss.getLocalPort();
        }
    }

    /** Answers "company" itself: to a request, and to the first bytes inside a tunnel. */
    private static final class FakeProxy implements AutoCloseable {
        private final ServerSocket socket = new ServerSocket(0, 20, InetAddress.getByName("127.0.0.1"));
        final List<String> asked = new CopyOnWriteArrayList<>();

        FakeProxy() throws IOException {
            Thread.ofVirtual().start(() -> {
                while (!socket.isClosed()) {
                    try {
                        Socket c = socket.accept();
                        Thread.ofVirtual().start(() -> serve(c));
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        int port() {
            return socket.getLocalPort();
        }

        private void serve(Socket c) {
            try (c) {
                String request = head(c.getInputStream());
                if (request.isEmpty()) return;
                asked.add(request.substring(0, request.indexOf("\r\n")));
                var out = c.getOutputStream();
                if (request.startsWith("CONNECT ")) {
                    out.write("HTTP/1.1 200 Connection established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                    c.getInputStream().read();
                    out.write("company".getBytes(StandardCharsets.US_ASCII));
                } else {
                    out.write("HTTP/1.1 200 OK\r\nContent-Length: 7\r\nConnection: close\r\n\r\ncompany".getBytes(StandardCharsets.US_ASCII));
                }
                out.flush();
                c.shutdownOutput();
            } catch (IOException ignored) {
                // the client went away
            }
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }
}
