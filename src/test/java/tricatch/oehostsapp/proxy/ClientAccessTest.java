package tricatch.oehostsapp.proxy;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.*;

class ClientAccessTest {

    @Test
    void anAddressThisPcLostIsAnotherDeviceSoonAfter() throws Exception {
        InetAddress a = InetAddress.getByName("192.0.2.10");
        long now = System.nanoTime(), second = 1_000_000_000L;
        assertTrue(ClientAccess.isThisPc(a, now, x -> true));
        assertTrue(ClientAccess.isThisPc(a, now + second, x -> false), "not looked up for every request");
        assertFalse(ClientAccess.isThisPc(a, now + 6 * second, x -> false));
        assertTrue(ClientAccess.isThisPc(a, now + 12 * second, x -> true), "and an address it gained is its own");
        assertTrue(ClientAccess.isThisPc(InetAddress.getLoopbackAddress(), now, x -> false));
    }
}
