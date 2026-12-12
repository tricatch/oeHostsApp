package tricatch.oehostsapp.proxy;

import tricatch.oehostsapp.net.Network;
import tricatch.oehostsapp.store.Store;
import tricatch.oehostsapp.web.PhoneSetup;
import tricatch.oehostsapp.web.ShareServer;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

class ForwardProxyTest {

    @TempDir
    Path dir;

    private HttpServer backend;

    @AfterEach
    void tearDown() {
        ForwardProxy.stop();
        if (backend != null) backend.stop(0);
    }

    @Test
    void parsesHostAndPort() {
        assertEquals(new ForwardProxy.HostPort("a.com", 443), ForwardProxy.HostPort.parse("a.com:443", 80));
        assertEquals(new ForwardProxy.HostPort("a.com", 80), ForwardProxy.HostPort.parse("a.com", 80));
        assertEquals(new ForwardProxy.HostPort("::1", 8080), ForwardProxy.HostPort.parse("[::1]:8080", 80));
        assertEquals(new ForwardProxy.HostPort("::1", 80), ForwardProxy.HostPort.parse("::1", 80));
    }

    @Test
    void routesSelectedHostsToTheirIpOverHttpAndConnect() throws Exception {
        backend = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        backend.createContext("/", ex -> {
            byte[] body = ("host=" + ex.getRequestHeaders().getFirst("Host")).getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream o = ex.getResponseBody()) {
                o.write(body);
            }
        });
        backend.start();
        int backendPort = backend.getAddress().getPort();

        Store s = Store.open(dir.resolve("data.json"));
        // Second profile maps the same host elsewhere: the first selected one wins.
        Store.Item a = s.create(Store.Kind.HOSTS, "en");
        s.updateContent(Store.Kind.HOSTS, a.id, "${PROXY_SVR} mapped.oehostsapp.test\n");
        s.toggleSelected(Store.Kind.HOSTS, a.id);
        Store.Item b = s.create(Store.Kind.HOSTS, "en");
        s.updateContent(Store.Kind.HOSTS, b.id, "10.255.255.1 mapped.oehostsapp.test\n");
        s.toggleSelected(Store.Kind.HOSTS, b.id);
        s.data.settings.fwdproxy.port = freePort();

        ForwardProxy.start(s);
        assertEquals(ForwardProxy.State.RUNNING, ForwardProxy.state(), ForwardProxy.error());

        // Plain HTTP through the proxy.
        HttpClient client = HttpClient.newBuilder()
                .proxy(ProxySelector.of(new InetSocketAddress("127.0.0.1", ForwardProxy.port())))
                .build();
        HttpResponse<String> r = client.send(HttpRequest.newBuilder(
                URI.create("http://mapped.oehostsapp.test:" + backendPort + "/")).build(), HttpResponse.BodyHandlers.ofString());
        assertEquals(200, r.statusCode());
        assertEquals("host=mapped.oehostsapp.test:" + backendPort, r.body());

        // A CONNECT tunnel (what Chrome uses for https) to the same mapped host.
        try (Socket sock = new Socket("127.0.0.1", ForwardProxy.port())) {
            sock.setSoTimeout(5000);
            OutputStream out = sock.getOutputStream();
            String target = "mapped.oehostsapp.test:" + backendPort;
            out.write(("CONNECT " + target + " HTTP/1.1\r\nHost: " + target + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.US_ASCII));
            assertTrue(in.readLine().contains(" 200 "));
            while (!in.readLine().isEmpty()) { /* rest of the CONNECT response */ }
            out.write(("GET / HTTP/1.1\r\nHost: " + target + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            assertTrue(in.readLine().contains(" 200 "));
            String line;
            String last = null;
            while ((line = in.readLine()) != null) last = line;
            assertEquals("host=" + target, last);
        }

        // Moving to another port: the old one is released.
        int old = ForwardProxy.port();
        s.data.settings.fwdproxy.port = freePort();
        ForwardProxy.restart();
        assertEquals(ForwardProxy.State.RUNNING, ForwardProxy.state());
        try (ServerSocket again = new ServerSocket(old, 1, InetAddress.getLoopbackAddress())) {
            assertTrue(again.isBound());
        }
    }

    @Test
    void listensOnEveryInterface() throws Exception {
        java.util.List<Network.Lan> lans = Network.addresses();
        org.junit.jupiter.api.Assumptions.assumeFalse(lans.isEmpty(), "no network card address on this machine");
        Store s = Store.open(dir.resolve("data.json"));
        s.data.settings.fwdproxy.port = freePort();
        ForwardProxy.start(s);
        assertEquals(ForwardProxy.State.RUNNING, ForwardProxy.state(), ForwardProxy.error());
        try (Socket local = new Socket("127.0.0.1", ForwardProxy.port())) {
            assertTrue(local.isConnected());
        }
        try (Socket lan = new Socket(lans.get(0).ip(), ForwardProxy.port())) {
            assertTrue(lan.isConnected());
        }
    }

    @Test
    void answersItsOwnPagesAndProxiesTheRest() throws Exception {
        java.util.List<Network.Lan> lans = Network.addresses();
        org.junit.jupiter.api.Assumptions.assumeFalse(lans.isEmpty(), "no network card address on this machine");
        String ip = lans.get(0).ip();
        Store s = Store.open(dir.resolve("data.json"));
        s.data.settings.fwdproxy.port = freePort();
        ForwardProxy.start(s);
        assertEquals(ForwardProxy.State.RUNNING, ForwardProxy.state(), ForwardProxy.error());
        int port = ForwardProxy.port();
        // A phone opening the QR code through this very proxy: this PC's address and this port.
        String url = PhoneSetup.pageUrl(ip, port);
        String page = statusLine(ip, port, "GET " + url + " HTTP/1.1\r\nHost: " + ip + ":" + port + "\r\n");
        assertTrue(page.contains(" 200 "), page);
        // A tool calling the URL directly (path only).
        String direct = statusLine("127.0.0.1", port, "GET " + ShareServer.ACTIVE_PATH + " HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n");
        assertTrue(direct.contains(" 200 "), direct);
        // A tunnel to the service itself is refused rather than looped.
        String loop = statusLine("127.0.0.1", port, "CONNECT 127.0.0.1:" + port + " HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n");
        assertTrue(loop.contains(" 403 "), loop);

        // Which requests are the service's own.
        assertEquals("/ssl", ForwardProxy.target(get("http://" + ip + ":" + port + "/ssl?x=1")).path());
        assertEquals("/active-hosts", ForwardProxy.target(get("/active-hosts")).path());
        assertEquals("/", ForwardProxy.target(get("http://localhost:" + port)).path());
        assertNull(ForwardProxy.target(get("http://" + ip + ":1/ssl")));
        assertNull(ForwardProxy.target(get("http://example.com:" + port + "/ssl")));
        assertNull(ForwardProxy.target(new io.netty.handler.codec.http.DefaultHttpRequest(
                io.netty.handler.codec.http.HttpVersion.HTTP_1_1, io.netty.handler.codec.http.HttpMethod.CONNECT, "example.com:443")));
    }

    @Test
    void sendsAnEnglishDateHeaderUnderAKoreanLocale() throws Exception {
        // LittleProxy fills a missing Date in the default locale; Korean names went out as "?".
        java.util.Locale before = java.util.Locale.getDefault();
        java.util.regex.Pattern rfc1123 = java.util.regex.Pattern.compile(
                "[A-Z][a-z]{2}, \\d{2} [A-Z][a-z]{2} \\d{4} \\d{2}:\\d{2}:\\d{2} GMT");
        // An upstream server that sends no Date at all.
        try (ServerSocket upstream = new ServerSocket(0, 5, InetAddress.getLoopbackAddress())) {
            Thread t = new Thread(() -> {
                try (Socket c = upstream.accept()) {
                    BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.US_ASCII));
                    String l;
                    while ((l = in.readLine()) != null && !l.isEmpty()) { /* request headers */ }
                    c.getOutputStream().write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\nConnection: close\r\n\r\nok"
                            .getBytes(StandardCharsets.US_ASCII));
                } catch (Exception ignored) {
                }
            });
            t.setDaemon(true);
            t.start();
            java.util.Locale.setDefault(java.util.Locale.KOREA);
            Store s = Store.open(dir.resolve("data.json"));
            s.data.settings.fwdproxy.port = freePort();
            ForwardProxy.start(s);
            assertEquals(ForwardProxy.State.RUNNING, ForwardProxy.state(), ForwardProxy.error());
            int port = ForwardProxy.port();

            String own = dateHeader(port, "GET " + ShareServer.ACTIVE_PATH + " HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n");
            assertTrue(rfc1123.matcher(own).matches(), "own page Date: " + own);
            String target = "127.0.0.1:" + upstream.getLocalPort();
            String proxied = dateHeader(port, "GET http://" + target + "/ HTTP/1.1\r\nHost: " + target + "\r\n");
            assertTrue(rfc1123.matcher(proxied).matches(), "proxied Date: " + proxied);
        } finally {
            java.util.Locale.setDefault(before);
        }
    }

    /** The Date header value of the response to {@code head} sent to the proxy on 127.0.0.1. */
    private static String dateHeader(int port, String head) throws Exception {
        try (Socket sock = new Socket("127.0.0.1", port)) {
            sock.setSoTimeout(5000);
            sock.getOutputStream().write((head + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            BufferedReader in = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.ISO_8859_1));
            String status = in.readLine();
            assertNotNull(status);
            assertTrue(status.contains(" 200 "), status);
            String l;
            while ((l = in.readLine()) != null && !l.isEmpty()) {
                if (l.regionMatches(true, 0, "date:", 0, 5)) return l.substring(5).trim();
            }
            return "(no Date header)";
        }
    }

    private static io.netty.handler.codec.http.HttpRequest get(String uri) {
        return new io.netty.handler.codec.http.DefaultHttpRequest(io.netty.handler.codec.http.HttpVersion.HTTP_1_1,
                io.netty.handler.codec.http.HttpMethod.GET, uri);
    }

    @Test
    void asksOnceAboutAnotherDeviceAndKeepsTheAnswer() throws Exception {
        ClientAccess.attach(null); // memory only: an earlier test's store is gone with its temp folder
        ClientAccess.clear();
        java.util.List<ClientAccess.Request> asked = new java.util.ArrayList<>();
        ClientAccess.setAsker(asked::add);
        try {
            InetAddress phone = InetAddress.getByAddress(new byte[]{(byte) 203, 0, 113, 7});
            // This PC itself is never asked.
            assertEquals(ClientAccess.Decision.ALLOWED, ClientAccess.check(InetAddress.getLoopbackAddress()));
            for (Network.Lan l : Network.addresses()) {
                assertEquals(ClientAccess.Decision.ALLOWED, ClientAccess.check(InetAddress.getByName(l.ip())), l.ip());
            }
            assertTrue(asked.isEmpty());

            // Another device: asked once, refused while waiting.
            assertEquals(ClientAccess.Decision.PENDING, ClientAccess.check(phone));
            assertEquals(ClientAccess.Decision.PENDING, ClientAccess.check(phone));
            assertEquals(1, asked.size());
            assertEquals(new ClientAccess.Request("203.0.113.7"), asked.get(0));

            ClientAccess.decide(asked.get(0), true);
            assertEquals(ClientAccess.Decision.ALLOWED, ClientAccess.check(phone));
            assertEquals(java.util.List.of(new ClientAccess.Entry("203.0.113.7", true)), ClientAccess.decisions());

            // Cleared: asked again; a refusal holds.
            ClientAccess.clear();
            assertEquals(ClientAccess.Decision.PENDING, ClientAccess.check(phone));
            assertEquals(2, asked.size());
            ClientAccess.decide(asked.get(1), false);
            assertEquals(ClientAccess.Decision.DENIED, ClientAccess.check(phone));
            assertEquals(2, asked.size());
        } finally {
            ClientAccess.setAsker(null);
            ClientAccess.clear();
        }
    }

    @Test
    void refusingOrRemovingADeviceClosesItsOpenConnections() throws Exception {
        ClientAccess.attach(null);
        ClientAccess.clear();
        java.util.List<ClientAccess.Request> asked = new java.util.ArrayList<>();
        ClientAccess.setAsker(asked::add);
        ClientAccess.setRevoker(ForwardProxy::closeConnections);
        try {
            InetAddress phone = InetAddress.getByAddress(new byte[]{(byte) 203, 0, 113, 12});
            InetAddress tablet = InetAddress.getByAddress(new byte[]{(byte) 203, 0, 113, 13});
            ClientAccess.check(phone);
            ClientAccess.decide(asked.get(0), true);
            ClientAccess.check(tablet);
            ClientAccess.decide(asked.get(1), true);

            // An HTTPS tunnel opened while allowed passes bytes without another check.
            var tunnel = new io.netty.channel.embedded.EmbeddedChannel();
            var keepAlive = new io.netty.channel.embedded.EmbeddedChannel();
            var other = new io.netty.channel.embedded.EmbeddedChannel();
            ForwardProxy.track(phone, tunnel);
            ForwardProxy.track(phone, keepAlive);
            ForwardProxy.track(tablet, other);

            ClientAccess.forget("203.0.113.12");
            assertFalse(tunnel.isOpen());
            assertFalse(keepAlive.isOpen());
            assertTrue(other.isOpen(), "another device keeps its connections");

            // Asked again and refused: a connection opened meanwhile is closed, too.
            ClientAccess.check(phone);
            var again = new io.netty.channel.embedded.EmbeddedChannel();
            ForwardProxy.track(phone, again);
            ClientAccess.decide(asked.get(2), false);
            assertFalse(again.isOpen());

            ClientAccess.clear();
            assertFalse(other.isOpen());
        } finally {
            ClientAccess.setAsker(null);
            ClientAccess.setRevoker(null);
            ClientAccess.clear();
        }
    }

    @Test
    void keepsTheModelOrOsAListedDeviceNames() throws Exception {
        Path file = dir.resolve("data.json");
        java.util.List<ClientAccess.Request> asked = new java.util.ArrayList<>();
        ClientAccess.setAsker(asked::add);
        try {
            ClientAccess.attach(Store.open(file));
            ClientAccess.clear();
            String reduced = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36";
            // Not listed yet: nothing is kept.
            ClientAccess.seen("203.0.113.20", reduced, null);
            assertTrue(ClientAccess.decisions().isEmpty());

            ClientAccess.check(InetAddress.getByAddress(new byte[]{(byte) 203, 0, 113, 20}));
            ClientAccess.decide(asked.get(0), true);
            assertNull(ClientAccess.decisions().get(0).device(), "only the address at first");

            ClientAccess.seen("203.0.113.20", reduced, null);
            assertEquals(new ClientAccess.Entry("203.0.113.20", true, null, "Android"), ClientAccess.decisions().get(0));
            ClientAccess.seen("203.0.113.20", "okhttp/4.12.0", null); // names nothing: kept as it was
            ClientAccess.seen("203.0.113.20", "Dalvik/2.1.0 (Linux; U; Android 14; SM-S918N Build/UP1A)", null);
            ClientAccess.Entry e = ClientAccess.decisions().get(0);
            assertEquals(new ClientAccess.Entry("203.0.113.20", true, "SM-S918N", "Android 14"), e);
            assertEquals("SM-S918N", e.device());
            // Once the model is known, later requests change nothing.
            ClientAccess.seen("203.0.113.20", "Mozilla/5.0 (Linux; Android 14; Pixel 8)", null);
            assertEquals(e, ClientAccess.decisions().get(0));

            // Saved, and kept when the answer changes.
            ClientAccess.attach(Store.open(file));
            assertEquals(java.util.List.of(e), ClientAccess.decisions());
            ClientAccess.decide(new ClientAccess.Request("203.0.113.20"), false);
            assertEquals(new ClientAccess.Entry("203.0.113.20", false, "SM-S918N", "Android 14"), ClientAccess.decisions().get(0));
        } finally {
            ClientAccess.setAsker(null);
            ClientAccess.clear();
            ClientAccess.attach(null);
        }
    }

    @Test
    void aDecryptedRequestIsTracedToTheDeviceByTheTunnelsLocalEnd() throws Exception {
        ClientAccess.attach(null);
        ClientAccess.clear();
        java.util.List<ClientAccess.Request> asked = new java.util.ArrayList<>();
        ClientAccess.setAsker(asked::add);
        try (ServerSocket reverse = new ServerSocket(0, 50, InetAddress.getLoopbackAddress())) {
            InetAddress phone = InetAddress.getByAddress(new byte[]{(byte) 203, 0, 113, 21});
            ClientAccess.check(phone);
            ClientAccess.decide(asked.get(0), true);

            // The service's connection to the reverse proxy, opened for the phone's CONNECT.
            var group = new io.netty.channel.nio.NioEventLoopGroup(1);
            try {
                io.netty.channel.Channel server = new io.netty.bootstrap.Bootstrap().group(group)
                        .channel(io.netty.channel.socket.nio.NioSocketChannel.class)
                        .handler(new io.netty.channel.ChannelInboundHandlerAdapter())
                        .connect(reverse.getLocalSocketAddress()).sync().channel();
                ForwardProxy.dialed(server, phone);
                // Listeners run in order: once this one has, the service's own has too.
                java.util.concurrent.CountDownLatch forgotten = new java.util.concurrent.CountDownLatch(1);
                server.closeFuture().addListener(f -> forgotten.countDown());
                InetSocketAddress local = (InetSocketAddress) server.localAddress();
                String iphone = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_1 like Mac OS X) AppleWebKit/605.1.15";

                // Another connection's request is not the phone's.
                ForwardProxy.decrypted(new InetSocketAddress(local.getAddress(), local.getPort() == 65535 ? 1 : local.getPort() + 1),
                        h -> h.equals("User-Agent") ? iphone : null);
                assertNull(ClientAccess.decisions().get(0).device());

                ForwardProxy.decrypted(local, h -> h.equals("User-Agent") ? iphone : null);
                assertEquals("iOS 18.1", ClientAccess.decisions().get(0).device());

                // Closed: its port no longer names the phone.
                server.close().sync();
                assertTrue(forgotten.await(5, java.util.concurrent.TimeUnit.SECONDS));
                ClientAccess.clear();
                ClientAccess.check(phone);
                ClientAccess.decide(asked.get(1), true);
                ForwardProxy.decrypted(local, h -> h.equals("User-Agent") ? iphone : null);
                assertNull(ClientAccess.decisions().get(0).device());
            } finally {
                group.shutdownGracefully().sync();
            }
        } finally {
            ClientAccess.setAsker(null);
            ClientAccess.clear();
        }
    }

    @Test
    void savesTheAnswersAndRemovesThemOneByOneOrAll() throws Exception {
        Path file = dir.resolve("data.json");
        java.util.List<ClientAccess.Request> asked = new java.util.ArrayList<>();
        ClientAccess.setAsker(asked::add);
        try {
            ClientAccess.attach(Store.open(file));
            ClientAccess.clear();
            InetAddress phone = InetAddress.getByAddress(new byte[]{(byte) 203, 0, 113, 8});
            InetAddress tablet = InetAddress.getByAddress(new byte[]{(byte) 203, 0, 113, 9});
            ClientAccess.check(phone);
            ClientAccess.check(tablet);
            ClientAccess.decide(asked.get(0), true);
            ClientAccess.decide(asked.get(1), false);

            // As after a restart: a fresh store from the same file brings the answers back.
            ClientAccess.attach(Store.open(file));
            assertEquals(java.util.List.of(new ClientAccess.Entry("203.0.113.8", true),
                    new ClientAccess.Entry("203.0.113.9", false)), ClientAccess.decisions());
            assertEquals(ClientAccess.Decision.ALLOWED, ClientAccess.check(phone));
            assertEquals(ClientAccess.Decision.DENIED, ClientAccess.check(tablet));
            assertEquals(2, asked.size());

            // One removed: only that device is asked again, and the file no longer has it.
            ClientAccess.forget("203.0.113.9");
            assertEquals(ClientAccess.Decision.PENDING, ClientAccess.check(tablet));
            assertEquals(3, asked.size());
            assertEquals(1, Store.open(file).data.settings.fwdproxy.devices.size());

            ClientAccess.clear();
            assertTrue(Store.open(file).data.settings.fwdproxy.devices.isEmpty());
        } finally {
            ClientAccess.setAsker(null);
            ClientAccess.attach(null);
            ClientAccess.clear();
        }
    }

    /** Sends one request (headers without the final blank line) and returns the response's status line. */
    private static String statusLine(String host, int port, String head) throws Exception {
        try (Socket sock = new Socket(host, port)) {
            sock.setSoTimeout(5000);
            OutputStream out = sock.getOutputStream();
            out.write((head + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            out.flush();
            return new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.US_ASCII)).readLine();
        }
    }

    @Test
    void reportsAPortInUse() throws Exception {
        try (ServerSocket taken = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            Store s = Store.open(dir.resolve("data.json"));
            s.data.settings.fwdproxy.port = taken.getLocalPort();
            ForwardProxy.start(s);
            assertEquals(ForwardProxy.State.FAILED, ForwardProxy.state());
            assertNotNull(ForwardProxy.error());
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket ss = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return ss.getLocalPort();
        }
    }
}
