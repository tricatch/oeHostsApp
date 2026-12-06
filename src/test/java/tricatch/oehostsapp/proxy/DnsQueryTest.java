package tricatch.oehostsapp.proxy;

import org.junit.jupiter.api.Test;

import java.net.InetAddress;

import static org.junit.jupiter.api.Assertions.*;

class DnsQueryTest {

    private static DnsQuery client(FakeDns dns) {
        return new DnsQuery(dns.address(), 300, 2);
    }

    @Test
    void returnsTheARecordsWithTheirTtl() throws Exception {
        try (FakeDns dns = new FakeDns()) {
            dns.add("api.dev.test", new FakeDns.Rr(DnsQuery.TYPE_A, "10.1.2.3", 42));
            DnsQuery.Answer a = client(dns).lookup("API.dev.test.");
            assertEquals(InetAddress.getByName("10.1.2.3"), a.addresses().get(0));
            assertEquals(42, a.ttlSeconds());
        }
    }

    @Test
    void fallsBackToAaaaWhenThereIsNoARecord() throws Exception {
        try (FakeDns dns = new FakeDns()) {
            dns.a("v6.dev.test", "fd00::5");
            assertEquals(InetAddress.getByName("fd00::5"), client(dns).lookup("v6.dev.test").addresses().get(0));
        }
    }

    @Test
    void followsAliasesInTheAnswerAndAsksAgainWhenTheAnswerStopsAtOne() throws Exception {
        try (FakeDns dns = new FakeDns()) {
            dns.cname("www.dev.test", "edge.dev.test").cname("edge.dev.test", "node.dev.test").a("node.dev.test", "10.9.9.9");
            assertEquals(InetAddress.getByName("10.9.9.9"), client(dns).lookup("www.dev.test").addresses().get(0));

            dns.followAliases = false; // an answer with the alias only: the client asks for its target
            assertEquals(InetAddress.getByName("10.9.9.9"), client(dns).lookup("www.dev.test").addresses().get(0));
        }
    }

    @Test
    void anUnknownNameIsNotFound() throws Exception {
        try (FakeDns dns = new FakeDns()) {
            dns.a("known.dev.test", "10.0.0.1");
            assertThrows(DnsQuery.NotFound.class, () -> client(dns).lookup("unknown.dev.test"));
            // A name with neither A nor AAAA.
            dns.add("empty.dev.test", new FakeDns.Rr(16, "x", 60));
            assertThrows(DnsQuery.NotFound.class, () -> client(dns).lookup("empty.dev.test"));
        }
    }

    @Test
    void anErrorAnswerFailsWithoutCountingAsNoAnswer() throws Exception {
        try (FakeDns dns = new FakeDns()) {
            dns.forcedRcode = 2;
            DnsQuery.Failed f = assertThrows(DnsQuery.Failed.class, () -> client(dns).lookup("x.dev.test"));
            assertFalse(f.noAnswer);
            assertTrue(f.getMessage().contains("SERVFAIL"), f.getMessage());
        }
    }

    @Test
    void retriesOverTcpWhenTheUdpAnswerIsTruncated() throws Exception {
        try (FakeDns dns = new FakeDns()) {
            dns.a("big.dev.test", "10.4.4.4");
            dns.truncateUdp = true;
            assertEquals(InetAddress.getByName("10.4.4.4"), client(dns).lookup("big.dev.test").addresses().get(0));
            assertTrue(dns.tcpQueries.get() >= 1);
        }
    }

    @Test
    void aSilentServerFailsAsNoAnswerAfterTheAttempts() throws Exception {
        try (FakeDns dns = new FakeDns()) {
            dns.silent = true;
            long t0 = System.nanoTime();
            DnsQuery.Failed f = assertThrows(DnsQuery.Failed.class, () -> client(dns).lookup("x.dev.test"));
            assertTrue(f.noAnswer);
            assertEquals(2, dns.udpQueries.get());
            assertTrue((System.nanoTime() - t0) / 1_000_000 < 3000);
        }
    }

    @Test
    void refusesWhatIsNotAHostName() throws Exception {
        try (FakeDns dns = new FakeDns()) {
            assertThrows(DnsQuery.NotFound.class, () -> client(dns).lookup("bad..name"));
            assertThrows(DnsQuery.NotFound.class, () -> client(dns).lookup("x".repeat(64) + ".test"));
            assertEquals(0, dns.udpQueries.get());
        }
    }

    @Test
    void ignoresMalformedAnswers() {
        assertNull(DnsQuery.Message.parseOrNull(new byte[]{1, 2, 3}, 3));
        // A compression pointer that points at itself.
        byte[] loop = {0, 1, (byte) 0x81, (byte) 0x80, 0, 1, 0, 0, 0, 0, 0, 0, (byte) 0xC0, 12, 0, 1, 0, 1};
        assertNull(DnsQuery.Message.parseOrNull(loop, loop.length));
    }
}
