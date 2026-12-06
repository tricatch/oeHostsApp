package tricatch.oehostsapp.proxy;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** A DNS server on 127.0.0.1 (UDP and TCP on the same port) answering from a fixed table, for tests. */
final class FakeDns implements AutoCloseable {

    /** One record: an address ("10.0.0.1", "::1") or, for a CNAME, the target name. */
    record Rr(int type, String value, long ttl) {}

    final Map<String, List<Rr>> table = new ConcurrentHashMap<>();
    /** Answer UDP with the TC bit and no record, so the client has to ask over TCP. */
    volatile boolean truncateUdp;
    /** Never answer. */
    volatile boolean silent;
    /** Put the CNAME target's records into the same answer (as recursive servers do). */
    volatile boolean followAliases = true;
    /** Answer with this RCODE (2 = SERVFAIL, 5 = REFUSED) instead of looking anything up. */
    volatile int forcedRcode;
    /** Wait this long before each UDP answer. */
    volatile int delayMs;
    final AtomicInteger udpQueries = new AtomicInteger(), tcpQueries = new AtomicInteger();

    private final DatagramSocket udp;
    private final ServerSocket tcp;
    private volatile boolean closed;

    FakeDns() throws Exception {
        InetAddress lo = InetAddress.getLoopbackAddress();
        // Same port number for UDP and TCP, as a DNS server has.
        ServerSocket t = null;
        DatagramSocket u = null;
        for (int i = 0; i < 20 && t == null; i++) {
            u = new DatagramSocket(new InetSocketAddress(lo, 0));
            try {
                t = new ServerSocket(u.getLocalPort(), 5, lo);
            } catch (java.io.IOException e) {
                u.close();
            }
        }
        if (t == null) throw new IllegalStateException("no free port pair");
        udp = u;
        tcp = t;
        Thread.ofVirtual().start(this::serveUdp);
        Thread.ofVirtual().start(this::serveTcp);
    }

    InetSocketAddress address() {
        return new InetSocketAddress(InetAddress.getLoopbackAddress(), udp.getLocalPort());
    }

    FakeDns a(String name, String ip) {
        return add(name, new Rr(ip.indexOf(':') >= 0 ? DnsQuery.TYPE_AAAA : DnsQuery.TYPE_A, ip, 60));
    }

    FakeDns cname(String name, String target) {
        return add(name, new Rr(DnsQuery.TYPE_CNAME, target, 60));
    }

    FakeDns add(String name, Rr rr) {
        table.computeIfAbsent(name.toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(rr);
        return this;
    }

    private void serveUdp() {
        byte[] buf = new byte[1500];
        while (!closed) {
            try {
                DatagramPacket p = new DatagramPacket(buf, buf.length);
                udp.receive(p);
                udpQueries.incrementAndGet();
                if (silent) continue;
                if (delayMs > 0) Thread.sleep(delayMs);
                byte[] res = respond(java.util.Arrays.copyOf(buf, p.getLength()), truncateUdp);
                udp.send(new DatagramPacket(res, res.length, p.getSocketAddress()));
            } catch (Exception e) {
                if (closed) return;
            }
        }
    }

    private void serveTcp() {
        while (!closed) {
            try (Socket s = tcp.accept()) {
                tcpQueries.incrementAndGet();
                DataInputStream in = new DataInputStream(s.getInputStream());
                byte[] q = in.readNBytes(in.readUnsignedShort());
                if (silent) continue;
                byte[] res = respond(q, false);
                OutputStream out = s.getOutputStream();
                out.write(new byte[]{(byte) (res.length >> 8), (byte) res.length});
                out.write(res);
                out.flush();
            } catch (Exception e) {
                if (closed) return;
            }
        }
    }

    private byte[] respond(byte[] q, boolean truncated) {
        int p = 12;
        StringBuilder name = new StringBuilder();
        while (q[p] != 0) {
            int l = q[p++];
            if (!name.isEmpty()) name.append('.');
            name.append(new String(q, p, l, StandardCharsets.US_ASCII));
            p += l;
        }
        p++;
        int qtype = ((q[p] & 0xFF) << 8) | (q[p + 1] & 0xFF);
        byte[] question = java.util.Arrays.copyOfRange(q, 12, p + 4);
        String qname = name.toString().toLowerCase(Locale.ROOT);

        List<String[]> answers = new ArrayList<>(); // owner, type, value, ttl
        int rcode = forcedRcode;
        if (rcode == 0 && !truncated) {
            if (!table.containsKey(qname)) {
                rcode = 3;
            } else {
                collect(qname, qtype, answers, 0);
            }
        }
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        u16(b, ((q[0] & 0xFF) << 8) | (q[1] & 0xFF));
        u16(b, 0x8180 | (truncated ? 0x0200 : 0) | rcode);
        u16(b, 1);
        u16(b, answers.size());
        u16(b, 0);
        u16(b, 0);
        b.writeBytes(question);
        for (String[] a : answers) {
            if (a[0].equals(qname)) u16(b, 0xC00C); // compressed: points at the question's name
            else b.writeBytes(name(a[0]));
            int type = Integer.parseInt(a[1]);
            u16(b, type);
            u16(b, 1);
            long ttl = Long.parseLong(a[3]);
            u16(b, (int) (ttl >> 16));
            u16(b, (int) ttl);
            byte[] data;
            try {
                data = type == DnsQuery.TYPE_CNAME ? name(a[2]) : InetAddress.getByName(a[2]).getAddress();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            u16(b, data.length);
            b.writeBytes(data);
        }
        return b.toByteArray();
    }

    private void collect(String owner, int qtype, List<String[]> out, int depth) {
        List<Rr> rrs = table.getOrDefault(owner, List.of());
        for (Rr r : rrs) {
            if (r.type() == DnsQuery.TYPE_CNAME) {
                out.add(new String[]{owner, String.valueOf(r.type()), r.value(), String.valueOf(r.ttl())});
                if (followAliases && depth < 10) collect(r.value().toLowerCase(Locale.ROOT), qtype, out, depth + 1);
                return;
            }
        }
        for (Rr r : rrs) {
            if (r.type() == qtype) out.add(new String[]{owner, String.valueOf(r.type()), r.value(), String.valueOf(r.ttl())});
        }
    }

    private static byte[] name(String n) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (String l : n.split("\\.")) {
            b.write(l.length());
            b.writeBytes(l.getBytes(StandardCharsets.US_ASCII));
        }
        b.write(0);
        return b.toByteArray();
    }

    private static void u16(ByteArrayOutputStream b, int v) {
        b.write(v >> 8);
        b.write(v);
    }

    @Override
    public void close() throws Exception {
        closed = true;
        udp.close();
        tcp.close();
    }
}
