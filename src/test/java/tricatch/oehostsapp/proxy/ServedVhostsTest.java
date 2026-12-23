package tricatch.oehostsapp.proxy;

import tricatch.oehostsapp.Listeners;
import tricatch.oehostsapp.store.Store;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tricatch.oe.proxy.ReverseProxyServer;
import tricatch.oe.proxy.exception.NotFoundProxyVirtualHostsException;

import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class ServedVhostsTest {

    private static final String LOGIN = "login.example.test";
    private static final String VHOSTS = "virtual:\n" + entry("Login.example.test") + entry("other.test");

    @TempDir
    Path dir;

    private static String entry(String domain) {
        return "  - domain: " + domain + "\n    location:\n      - host: http://127.0.0.1:8080\n        path: ['/**']\n";
    }

    private static List<String> leftOut(boolean ssl, String domains, String... hosts) {
        return ServedVhosts.of(new ServedVhosts.Inputs(List.of(VHOSTS), List.of(hosts), ssl, domains)).leftOut();
    }

    @Test
    void leavesOutOnlyTheSslProxysDomainsThatNoProfilePointsHere() {
        ServedVhosts s = ServedVhosts.of(new ServedVhosts.Inputs(List.of(VHOSTS), List.of(), true, "*.example.test"));
        assertEquals(List.of(LOGIN), s.leftOut());
        assertEquals(Set.of("other.test"), Vhosts.domains(List.of(s.yaml())));

        assertEquals(List.of(), leftOut(false, "*.example.test"), "the SSL proxy is off");
        assertEquals(List.of(), leftOut(true, "*.example.test\n!" + LOGIN), "excluded from the SSL proxy");
        assertEquals("", ServedVhosts.of(new ServedVhosts.Inputs(List.of(VHOSTS), List.of(), true, "*")).yaml());
    }

    @Test
    void aProfilePointingAtThisPcKeepsTheVhost() {
        for (String ip : List.of("127.0.0.1", "${PROXY_SVR}", "::1", "0.0.0.0")) {
            assertEquals(List.of(), leftOut(true, "*.example.test", ip + " " + LOGIN), ip);
        }
        assertEquals(List.of(LOGIN), leftOut(true, "*.example.test", "192.0.2.7 " + LOGIN));
        assertEquals(List.of(LOGIN), leftOut(true, "*.example.test", "#127.0.0.1 " + LOGIN));
        assertEquals(List.of(LOGIN), leftOut(true, "*.example.test", "192.0.2.7 " + LOGIN, "127.0.0.1 " + LOGIN), "the first profile wins");
    }

    @Test
    void wildcardLinesCountAsInChrome_butTheNameItselfDecides() {
        assertEquals(List.of(), leftOut(true, "*.example.test", "127.0.0.1 *.example.test"));
        assertEquals(List.of(LOGIN), leftOut(true, "*.example.test", "127.0.0.1 *.other.test"));
        assertEquals(List.of(LOGIN), leftOut(true, "*.example.test", "127.0.0.1 *.example.test\n192.0.2.7 " + LOGIN));
        assertEquals(List.of(), leftOut(true, "*.example.test", "192.0.2.7 *.example.test\n127.0.0.1 " + LOGIN));
    }

    @Test
    void theProxyFollowsEveryChangeFromTheNextRequestOn() throws Exception {
        Store s = Store.open(dir.resolve("data.json"));
        String vhost = add(s, Store.Kind.VHOSTS, "virtual:\n" + entry(LOGIN));
        String hosts = add(s, Store.Kind.HOSTS, "127.0.0.1 " + LOGIN);
        s.data.settings.sslProxy.domains = "*.example.test";
        s.save();
        int[] fired = {0};
        ReverseProxyServer.setDefaultOwner(ProxyRuntime.OWNER);
        ReverseProxyServer.setVirtualHostsLoader((owner, ip) -> ProxyRuntime.loadVirtualHosts(s));
        try (Listeners.Subscription watch = ProxyRuntime.watch(s);
             Listeners.Subscription routes = ProxyRuntime.onRoutesChange(() -> fired[0]++)) {
            assertTrue(serves());
            s.data.settings.sslProxy.enabled = true;
            s.save();
            assertTrue(serves(), "the profile points here");
            s.toggleSelected(Store.Kind.HOSTS, hosts);
            assertFalse(serves(), "the profile is off");
            s.toggleSelected(Store.Kind.HOSTS, hosts);
            assertTrue(serves(), "and on again");
            s.updateContent(Store.Kind.HOSTS, hosts, "192.0.2.7 " + LOGIN);
            assertFalse(serves(), "another address");
            s.data.settings.sslProxy.enabled = false;
            s.save();
            assertTrue(serves(), "the SSL proxy is off");
            s.toggleSelected(Store.Kind.VHOSTS, vhost);
            assertFalse(serves(), "the vhost is off");

            int before = fired[0];
            s.save();
            assertEquals(before, fired[0], "nothing the routes depend on changed");
        } finally {
            ReverseProxyServer.setVirtualHostsLoader(null);
            ReverseProxyServer.setDefaultOwner(null);
            ReverseProxyServer.clearVirtualHosts(ProxyRuntime.OWNER);
        }
    }

    private static String add(Store s, Store.Kind kind, String content) {
        Store.Item i = s.create(kind, "en");
        s.updateContent(kind, i.id, content);
        s.toggleSelected(kind, i.id);
        return i.id;
    }

    private static boolean serves() {
        try {
            return ReverseProxyServer.getVirtualHosts("127.0.0.1", null).containsKey(LOGIN);
        } catch (NotFoundProxyVirtualHostsException e) {
            return false;
        }
    }
}
