package tricatch.oehostsapp.proxy;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tricatch.oe.proxy.ReverseProxyServer;
import tricatch.oehostsapp.net.Network;
import tricatch.oehostsapp.store.Store;

import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProxyRuntimeTest {

    @TempDir
    Path dir;

    @Test
    void aRestartThatCannotOpenThePort_isShownAsFailed_andARetryRecovers() throws Exception {
        var https = ReverseProxyServer.getConfig().getHttps();
        int savedPort = https.getPort();
        InetAddress lo = InetAddress.getByName("127.0.0.1");
        Store store = Store.open(dir.resolve("data.json"));
        store.data.settings.reverseProxy.bind = Network.LOOPBACK;
        try {
            int port = freePort();
            https.setPort(port);
            ProxyRuntime.start(dir, store);
            await(ProxyRuntime.State.RUNNING);
            new Socket(lo, port).close();

            try (ServerSocket taken = new ServerSocket(0, 1, lo)) {
                https.setPort(taken.getLocalPort());
                ProxyRuntime.restart();
                await(ProxyRuntime.State.FAILED);
                assertTrue(ProxyRuntime.error().contains(String.valueOf(taken.getLocalPort())), ProxyRuntime.error());
            }
            ProxyRuntime.restart();
            await(ProxyRuntime.State.RUNNING);
            new Socket(lo, https.getPort()).close();
        } finally {
            https.setPort(savedPort);
            ReverseProxyServer.setBindAddresses();
            ReverseProxyServer.setDefaultOwner(null);
            ReverseProxyServer.setVirtualHostsLoader(null);
            ReverseProxyServer.setErrorPageRenderer(null);
            ExternalProxy.attach(null);
        }
    }

    private static void await(ProxyRuntime.State state) throws InterruptedException {
        for (int i = 0; i < 150 && ProxyRuntime.state() != state; i++) Thread.sleep(100);
        assertEquals(state, ProxyRuntime.state(), ProxyRuntime.error());
    }

    private static int freePort() throws Exception {
        try (ServerSocket s = new ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))) {
            return s.getLocalPort();
        }
    }
}
