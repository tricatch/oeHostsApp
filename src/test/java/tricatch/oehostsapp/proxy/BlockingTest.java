package tricatch.oehostsapp.proxy;

import tricatch.oehostsapp.Listeners;
import tricatch.oehostsapp.store.Store;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

class BlockingTest {

    @TempDir
    Path dir;

    private Listeners.Subscription capture;

    @AfterEach
    void tearDown() throws Exception {
        if (capture != null) capture.close();
        ForwardProxy.stop();
        Blocking.attach(null);
    }

    @Test
    void theListTakesNamesAndAddresses() {
        HostList l = HostList.parse("# ads\n*.ads.test\n!ok.ads.test\n10.0.0.1\n2001:db8::1");
        for (String yes : List.of("ads.test", "X.ads.test.", "my_x.ads.test", "10.0.0.1", "[2001:DB8::1]")) assertTrue(l.matches(yes), yes);
        for (String no : List.of("ok.ads.test", "bads.test", "10.0.0.2", "")) assertFalse(l.matches(no), no);
        assertTrue(l.excludes("ok.ads.test"));
        HostList named = HostList.parse("my-api.test\n_dmarc.b_c.test");
        assertTrue(named.matches("_dmarc.b_c.test"));
        assertFalse(named.matches("my_api.test"), "another host than my-api.test");
        HostList all = HostList.parse("*\n!ok.test\n!10.0.0.9\n!2001:DB8:0::9");
        for (String yes : List.of("a.test", "10.0.0.1", "::1", "localhost", "my_x.test")) assertTrue(all.matches(yes), yes);
        for (String no : List.of("ok.test", "10.0.0.9", "2001:db8::9", "")) assertFalse(all.matches(no), no);
        for (String bad : List.of("*.10.0.0.1", "!*", "10.0.0.999", "a b", "a.1", "-a.test")) assertFalse(HostList.valid(bad), bad);
        assertTrue(HostList.parse("# nothing\n!a.test").isEmpty());
        assertTrue(HostList.parse("!a.test").excludes("a.test"));
        assertEquals(HostList.NONE, HostList.parse(""));
    }

    @Test
    void addingAndRemovingKeepTheOtherLines() {
        assertEquals("# mine\nb.test\na.test\n", HostList.with("# mine\nb.test", "A.test"));
        assertEquals("*.test\n", HostList.with("*.test\n", "a.test"));
        assertEquals("# mine\n*.a.test\n", HostList.without("# mine\n A.test \n*.a.test\na.test.", "a.test"));
        assertEquals("", HostList.without("My_x.test", "my_x.test"));
        assertEquals("!a.test\n", HostList.without("!a.test", "a.test"));
        assertEquals("a.test", Blocking.name("A.test:443"));
        assertEquals("2001:db8::1", Blocking.name("[2001:db8::1]:443"));
    }

    @Test
    void aBlockedHostIsRefusedAndRecorded_andTheRestPasses() throws Exception {
        try (ServerSocket site = new ServerSocket(0, 5, InetAddress.getLoopbackAddress()); ServerSocket free = new ServerSocket(0)) {
            Store s = Store.open(dir.resolve("data.json"));
            s.data.settings.fwdproxy.port = free.getLocalPort();
            free.close();
            s.data.settings.blocking.enabled = true;
            s.data.settings.blocking.hosts = "*.blocked.invalid";
            s.save();
            ForwardProxy.start(s);
            List<ForwardMonitor.Exchange> seen = new CopyOnWriteArrayList<>();
            capture = ForwardMonitor.start(x -> {
                if (!seen.contains(x)) seen.add(x);
            });
            // Neither name exists: a 502 would mean that it was looked up.
            assertTrue(status("CONNECT a.blocked.invalid:443 HTTP/1.1\r\nHost: x\r\n\r\n").contains(" 403 "));
            assertTrue(status("GET http://b.blocked.invalid/x HTTP/1.1\r\nHost: b.blocked.invalid\r\n\r\n").contains(" 403 "));
            assertTrue(status("CONNECT 127.0.0.1:" + site.getLocalPort() + " HTTP/1.1\r\nHost: x\r\n\r\n").contains(" 200 "));
            for (int i = 0; i < 100 && (seen.size() < 3 || !seen.get(0).ended() || !seen.get(1).ended()); i++) Thread.sleep(20);
            for (int i = 0; i < 2; i++) {
                assertEquals(ForwardMonitor.Failure.BLOCKED, seen.get(i).failure());
                assertEquals(403, seen.get(i).status());
                assertTrue(seen.get(i).ended());
            }
            assertNull(seen.get(2).failure());
        }
    }

    @Test
    void blockingClosesTheTunnelsThatExist() throws Exception {
        try (ServerSocket site = new ServerSocket(0, 5, InetAddress.getLoopbackAddress()); ServerSocket free = new ServerSocket(0)) {
            Store s = Store.open(dir.resolve("data.json"));
            s.data.settings.fwdproxy.port = free.getLocalPort();
            free.close();
            ForwardProxy.start(s);
            try (Socket c = new Socket("127.0.0.1", ForwardProxy.port())) {
                c.setSoTimeout(5000);
                c.getOutputStream().write(("CONNECT 127.0.0.1:" + site.getLocalPort() + " HTTP/1.1\r\nHost: x\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                BufferedReader in = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.US_ASCII));
                assertTrue(in.readLine().contains(" 200 "));
                while (!in.readLine().isEmpty()) { /* the rest of the head */ }
                HostList before = Blocking.effective();
                s.data.settings.blocking.enabled = true;
                s.data.settings.blocking.hosts = "127.0.0.1";
                s.save();
                Blocking.apply(before);
                int end;
                try {
                    end = in.read();
                } catch (java.net.SocketTimeoutException e) {
                    throw new AssertionError("the tunnel is still open", e);
                } catch (java.io.IOException e) {
                    end = -1;
                }
                assertEquals(-1, end);
            }
            // The service's own pages cannot be blocked away.
            assertTrue(status("GET /active-hosts HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n").contains(" 200 "));
            assertTrue(status("CONNECT 127.0.0.1:" + site.getLocalPort() + " HTTP/1.1\r\nHost: x\r\n\r\n").contains(" 403 "));
        }
    }

    private static String status(String request) throws Exception {
        try (Socket c = new Socket("127.0.0.1", ForwardProxy.port())) {
            c.setSoTimeout(5000);
            c.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            return new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.US_ASCII)).readLine();
        }
    }
}
