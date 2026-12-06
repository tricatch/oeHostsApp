package tricatch.oehostsapp.proxy;

import tricatch.oehostsapp.store.LauncherOptions;
import tricatch.oehostsapp.store.Store;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class DevDnsTest {

    @TempDir
    Path dir;

    private HttpServer backend;

    @AfterEach
    void tearDown() {
        ForwardProxy.stop();
        DevDns.attach(null);
        if (backend != null) backend.stop(0);
    }

    @Test
    void parsesTheServerAddress() {
        assertEquals(new InetSocketAddress("10.1.2.3", 53), DevDns.parseServer(" 10.1.2.3 "));
        assertEquals(new InetSocketAddress("10.1.2.3", 5353), DevDns.parseServer("10.1.2.3:5353"));
        assertEquals(53, DevDns.parseServer("fd00::1").getPort());
        assertEquals(5300, DevDns.parseServer("[fd00::1]:5300").getPort());
        for (String bad : new String[]{"", "  ", "dns.example.com", "10.1.2", "10.1.2.300", "10.1.2.3:0",
                "10.1.2.3:70000", "10.1.2.3:x", "[fd00::1", "[10.1.2.3]:53", "10.1.2.3:53:1"}) {
            assertNull(DevDns.parseServer(bad), bad);
        }
        assertNull(DevDns.parseServer(null));
    }

    @Test
    void isInForceOnlyWithTheProxyServerTheSwitchAndAValidAddress() {
        LauncherOptions o = new LauncherOptions();
        o.devDnsServer = "10.1.2.3";
        o.devDns = true;
        assertNull(DevDns.inForce(o));
        o.proxyServer = true;
        assertEquals(new InetSocketAddress("10.1.2.3", 53), DevDns.inForce(o));
        o.devDns = false;
        assertNull(DevDns.inForce(o));
        o.devDns = true;
        o.devDnsServer = "nope";
        assertNull(DevDns.inForce(o));
    }

    @Test
    void neverAsksForAddressesOrLocalhost() {
        for (String h : new String[]{"10.0.0.1", "::1", "[::1]", "localhost", "LOCALHOST.", "app.localhost"}) {
            assertFalse(DevDns.isAsked(h), h);
        }
        assertTrue(DevDns.isAsked("api.dev.test"));
        assertTrue(DevDns.isAsked("devserver"));
    }

    @Test
    void theProxyServiceResolvesThroughTheDevelopmentDnsOnly() throws Exception {
        backend = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        backend.createContext("/", ex -> {
            byte[] body = "ok".getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, body.length);
            try (OutputStream o = ex.getResponseBody()) {
                o.write(body);
            }
        });
        backend.start();
        int backendPort = backend.getAddress().getPort();

        try (FakeDns dns = new FakeDns()) {
            dns.a("dev.oehostsapp.test", "127.0.0.1");
            dns.a("mapped.oehostsapp.test", "10.255.255.1"); // the profile wins over this

            Store s = Store.open(dir.resolve("data.json"));
            Store.Item p = s.create(Store.Kind.HOSTS, "en");
            s.updateContent(Store.Kind.HOSTS, p.id, "127.0.0.1 mapped.oehostsapp.test\n");
            s.toggleSelected(Store.Kind.HOSTS, p.id);
            s.data.settings.fwdproxy.port = freePort();
            s.data.launcher.proxyServer = true;
            s.data.launcher.hostResolverRules = false;
            s.data.launcher.devDns = true;
            s.data.launcher.devDnsServer = "127.0.0.1:" + dns.address().getPort();
            s.save();

            ForwardProxy.start(s);
            assertEquals(ForwardProxy.State.RUNNING, ForwardProxy.state(), ForwardProxy.error());
            assertEquals(dns.address(), DevDns.effective());

            HttpClient client = HttpClient.newBuilder()
                    .proxy(ProxySelector.of(new InetSocketAddress("127.0.0.1", ForwardProxy.port())))
                    .build();
            assertEquals(200, get(client, "http://dev.oehostsapp.test:" + backendPort + "/"));
            assertEquals(200, get(client, "http://mapped.oehostsapp.test:" + backendPort + "/"));
            // localhost is never asked, and resolves as always.
            assertEquals(200, get(client, "http://localhost:" + backendPort + "/"));
            // Unknown to the development DNS: a failure, not the system DNS.
            assertEquals(502, get(client, "http://unknown.oehostsapp.test:" + backendPort + "/"));

            // The switch off: the development DNS is out of force, the proxy service restarts.
            InetSocketAddress before = DevDns.effective();
            synchronized (s) {
                s.data.launcher.devDns = false;
                s.save();
            }
            DevDns.apply(before);
            assertNull(DevDns.effective());
            assertEquals(ForwardProxy.State.RUNNING, ForwardProxy.state());
            int asked = dns.udpQueries.get();
            assertEquals(200, get(client, "http://mapped.oehostsapp.test:" + backendPort + "/"));
            assertEquals(asked, dns.udpQueries.get());
        }
    }

    @Test
    void aServerOutOfReachFailsFastAfterTheFirstTimeout() throws Exception {
        try (FakeDns dns = new FakeDns()) {
            dns.silent = true;
            Store s = Store.open(dir.resolve("data.json"));
            s.data.settings.fwdproxy.port = freePort();
            s.data.launcher.proxyServer = true;
            s.data.launcher.devDns = true;
            s.data.launcher.devDnsServer = "127.0.0.1:" + dns.address().getPort();
            s.save();
            ForwardProxy.start(s);

            assertThrows(java.net.UnknownHostException.class, () -> DevDns.resolve("a.oehostsapp.test"));
            int asked = dns.udpQueries.get();
            long t0 = System.nanoTime();
            assertThrows(java.net.UnknownHostException.class, () -> DevDns.resolve("b.oehostsapp.test"));
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 200);
            assertEquals(asked, dns.udpQueries.get());
        }
    }

    private Store devStore(FakeDns dns) throws Exception {
        Store s = Store.open(dir.resolve("data.json"));
        s.data.launcher.proxyServer = true;
        s.data.launcher.hostResolverRules = false;
        s.data.launcher.devDns = true;
        s.data.launcher.devDnsServer = "127.0.0.1:" + dns.address().getPort();
        s.save();
        return s;
    }

    /** Resolves every name at once from its own thread; the failures. */
    private static int resolveAtOnce(List<String> names) throws Exception {
        java.util.concurrent.CountDownLatch go = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.atomic.AtomicInteger failed = new java.util.concurrent.atomic.AtomicInteger();
        List<Thread> threads = new java.util.ArrayList<>();
        for (String n : names) {
            threads.add(Thread.ofVirtual().start(() -> {
                try {
                    go.await();
                    DevDns.resolve(n);
                } catch (java.net.UnknownHostException e) {
                    failed.incrementAndGet();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }));
        }
        go.countDown();
        for (Thread t : threads) t.join();
        return failed.get();
    }

    @Test
    void aBurstOfNewNamesWaitsForOneProbeOfAServerOutOfReach() throws Exception {
        try (FakeDns dns = new FakeDns()) {
            dns.silent = true;
            DevDns.attach(devStore(dns));
            List<String> names = new java.util.ArrayList<>();
            for (int i = 0; i < 8; i++) names.add("n" + i + ".oehostsapp.test");
            long t0 = System.nanoTime();
            assertEquals(8, resolveAtOnce(names));
            long ms = (System.nanoTime() - t0) / 1_000_000;
            // One probe (its attempts), not one per name.
            assertEquals(DevDns.ATTEMPTS, dns.udpQueries.get());
            assertTrue(ms < DevDns.ATTEMPTS * DevDns.TIMEOUT_MS + 1500, ms + " ms");
        }
    }

    @Test
    void oneLookupPerNameAtATime_andNewNamesInParallelOnceTheServerAnswered() throws Exception {
        try (FakeDns dns = new FakeDns()) {
            dns.a("same.oehostsapp.test", "10.0.0.7");
            for (int i = 0; i < 4; i++) dns.a("p" + i + ".oehostsapp.test", "10.0.1." + i);
            dns.delayMs = 200;
            DevDns.attach(devStore(dns));
            assertEquals(0, resolveAtOnce(java.util.Collections.nCopies(6, "same.oehostsapp.test")));
            assertEquals(1, dns.udpQueries.get());
            assertArrayEquals(InetAddress.getByName("10.0.0.7").getAddress(), DevDns.resolve("same.oehostsapp.test").getAddress());
            assertEquals(1, dns.udpQueries.get()); // kept

            assertEquals(0, resolveAtOnce(List.of("p0.oehostsapp.test", "p1.oehostsapp.test", "p2.oehostsapp.test", "p3.oehostsapp.test")));
            assertEquals(5, dns.udpQueries.get());
        }
    }

    private static int get(HttpClient client, String url) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.discarding()).statusCode();
    }

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) {
            return s.getLocalPort();
        }
    }
}
