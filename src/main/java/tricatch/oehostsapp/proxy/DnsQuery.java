package tricatch.oehostsapp.proxy;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * A minimal DNS client (RFC 1035) that asks one given server for a host's addresses: A first,
 * AAAA when the name has no A record. It follows CNAMEs, within an answer and with a new question
 * when the answer stops at an alias, and retries over TCP when a UDP answer is truncated. No
 * search suffix is added: the name is asked as it is. Written on the JDK alone (no dependency, no
 * native part).
 */
final class DnsQuery {

    /** The addresses of a name and how long they may be kept, in seconds. */
    record Answer(List<InetAddress> addresses, long ttlSeconds) {}

    /** The server answered that the name does not exist or has no address. */
    static final class NotFound extends UnknownHostException {
        NotFound(String message) {
            super(message);
        }
    }

    /** The server did not answer, or answered with an error. */
    static final class Failed extends UnknownHostException {
        final boolean noAnswer;

        Failed(String message, boolean noAnswer) {
            super(message);
            this.noAnswer = noAnswer;
        }
    }

    static final int TYPE_A = 1, TYPE_CNAME = 5, TYPE_AAAA = 28;
    private static final int CLASS_IN = 1;
    private static final int RCODE_NXDOMAIN = 3;
    private static final int MAX_ALIASES = 8;
    private static final int UDP_MAX = 4096;
    private static final SecureRandom RANDOM = new SecureRandom();

    private final InetSocketAddress server;
    private final int timeoutMs;
    private final int attempts;

    DnsQuery(InetSocketAddress server, int timeoutMs, int attempts) {
        this.server = server;
        this.timeoutMs = timeoutMs;
        this.attempts = attempts;
    }

    /** The addresses of {@code host}, A records first, then AAAA when there is no A record. */
    Answer lookup(String host) throws UnknownHostException {
        String name = canonical(host);
        if (!isValidName(name)) throw new NotFound(host + ": not a host name");
        Answer a = resolve(name, TYPE_A);
        if (!a.addresses().isEmpty()) return a;
        Answer aaaa = resolve(name, TYPE_AAAA);
        if (!aaaa.addresses().isEmpty()) return aaaa;
        throw new NotFound(host + ": no address on " + describe(server));
    }

    /** The records of {@code type} for {@code name}, following aliases; empty when there is none. */
    private Answer resolve(String name, int type) throws UnknownHostException {
        String current = name;
        long ttl = Long.MAX_VALUE;
        for (int hop = 0; hop <= MAX_ALIASES; hop++) {
            Message m = ask(current, type);
            if (m.rcode == RCODE_NXDOMAIN) throw new NotFound(name + ": not found on " + describe(server));
            if (m.rcode != 0) throw new Failed(name + ": " + describe(server) + " answered " + rcodeName(m.rcode), false);
            // Follow the aliases this answer already explains.
            String target = current;
            for (int i = 0; i <= MAX_ALIASES; i++) {
                Record alias = m.alias(target);
                if (alias == null) break;
                ttl = Math.min(ttl, alias.ttl());
                target = alias.target();
            }
            List<InetAddress> out = new ArrayList<>();
            for (Record r : m.answers) {
                if (r.type() == type && r.owner().equals(target)) {
                    out.add(InetAddress.getByAddress(r.data()));
                    ttl = Math.min(ttl, r.ttl());
                }
            }
            if (!out.isEmpty() || target.equals(current)) return new Answer(List.copyOf(out), ttl == Long.MAX_VALUE ? 0 : ttl);
            current = target; // the answer stopped at an alias: ask for its target
        }
        throw new Failed(name + ": too many aliases", false);
    }

    private Message ask(String name, int type) throws UnknownHostException {
        int id = RANDOM.nextInt(0x10000);
        byte[] query = encodeQuery(id, name, type);
        Message m = null;
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(timeoutMs);
            socket.connect(server);
            byte[] buf = new byte[UDP_MAX];
            for (int attempt = 0; attempt < attempts && m == null; attempt++) {
                socket.send(new DatagramPacket(query, query.length));
                long deadline = System.nanoTime() + timeoutMs * 1_000_000L;
                while (m == null) {
                    DatagramPacket p = new DatagramPacket(buf, buf.length);
                    try {
                        socket.receive(p);
                    } catch (SocketTimeoutException e) {
                        break;
                    }
                    Message r = Message.parseOrNull(buf, p.getLength());
                    // Not ours (a late answer to an earlier attempt, or noise): keep waiting.
                    if (r != null && r.id == id && r.response) m = r;
                    int left = (int) ((deadline - System.nanoTime()) / 1_000_000L);
                    if (m == null) {
                        if (left <= 0) break;
                        socket.setSoTimeout(left);
                    }
                }
                socket.setSoTimeout(timeoutMs);
            }
        } catch (IOException e) {
            throw new Failed(name + ": " + describe(server) + ": " + e.getMessage(), true);
        }
        if (m == null) throw new Failed(name + ": " + describe(server) + " did not answer", true);
        return m.truncated ? askTcp(id, name, type, query) : m;
    }

    private Message askTcp(int id, String name, int type, byte[] query) throws UnknownHostException {
        try (Socket s = new Socket()) {
            s.connect(server, timeoutMs);
            s.setSoTimeout(timeoutMs);
            OutputStream out = s.getOutputStream();
            out.write(new byte[]{(byte) (query.length >> 8), (byte) query.length});
            out.write(query);
            out.flush();
            DataInputStream din = new DataInputStream(s.getInputStream());
            int len = din.readUnsignedShort();
            byte[] buf = din.readNBytes(len);
            Message m = buf.length == len ? Message.parseOrNull(buf, len) : null;
            if (m == null || m.id != id || !m.response) {
                throw new Failed(name + ": " + describe(server) + " sent a malformed answer over TCP", false);
            }
            return m;
        } catch (UnknownHostException e) {
            throw e;
        } catch (IOException e) {
            throw new Failed(name + ": " + describe(server) + " (TCP): " + e.getMessage(), true);
        }
    }

    // ── Wire format ─────────────────────────────────────────────

    static byte[] encodeQuery(int id, String name, int type) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        short16(b, id);
        short16(b, 0x0100); // standard query, recursion desired
        short16(b, 1);      // one question
        short16(b, 0);
        short16(b, 0);
        short16(b, 0);
        for (String label : name.split("\\.")) {
            byte[] l = label.getBytes(StandardCharsets.US_ASCII);
            b.write(l.length);
            b.writeBytes(l);
        }
        b.write(0);
        short16(b, type);
        short16(b, CLASS_IN);
        return b.toByteArray();
    }

    private static void short16(ByteArrayOutputStream b, int v) {
        b.write(v >> 8);
        b.write(v);
    }

    /** An address or alias record of an answer: {@code data} holds an address, {@code target} an alias's name. */
    record Record(String owner, int type, long ttl, byte[] data, String target) {}

    /** The parts of a DNS response this client reads. */
    static final class Message {
        int id;
        boolean response, truncated;
        int rcode;
        final List<Record> answers = new ArrayList<>();
        private final Map<String, Record> aliases = new HashMap<>();

        /** The alias record of {@code owner}, or null. */
        Record alias(String owner) {
            return aliases.get(owner);
        }

        /** The response in {@code buf[0, len)}, or null when it is malformed. */
        static Message parseOrNull(byte[] buf, int len) {
            try {
                return parse(buf, len);
            } catch (RuntimeException e) {
                return null;
            }
        }

        static Message parse(byte[] buf, int len) {
            Reader r = new Reader(buf, len);
            Message m = new Message();
            m.id = r.u16();
            int flags = r.u16();
            m.response = (flags & 0x8000) != 0;
            m.truncated = (flags & 0x0200) != 0;
            m.rcode = flags & 0x000F;
            int qd = r.u16(), an = r.u16();
            r.u16(); // authority
            r.u16(); // additional
            for (int i = 0; i < qd; i++) {
                r.name();
                r.skip(4);
            }
            for (int i = 0; i < an; i++) {
                String owner = r.name();
                int type = r.u16();
                int cls = r.u16();
                long ttl = r.u32();
                int rdlen = r.u16();
                int start = r.pos;
                r.need(rdlen);
                if (cls != CLASS_IN) {
                    r.pos = start + rdlen;
                    continue;
                }
                String target = null;
                byte[] data = null;
                if (type == TYPE_CNAME) {
                    target = r.name();
                } else if ((type == TYPE_A && rdlen == 4) || (type == TYPE_AAAA && rdlen == 16)) {
                    data = java.util.Arrays.copyOfRange(buf, start, start + rdlen);
                }
                r.pos = start + rdlen;
                if (type == TYPE_CNAME || data != null) {
                    Record rec = new Record(owner, type, ttl, data, target);
                    m.answers.add(rec);
                    if (type == TYPE_CNAME) m.aliases.putIfAbsent(owner, rec);
                }
            }
            return m;
        }
    }

    private static final class Reader {
        final byte[] buf;
        final int len;
        int pos;

        Reader(byte[] buf, int len) {
            this.buf = buf;
            this.len = len;
        }

        void need(int n) {
            if (n < 0 || pos + n > len) throw new IllegalArgumentException("short message");
        }

        void skip(int n) {
            need(n);
            pos += n;
        }

        int u8() {
            need(1);
            return buf[pos++] & 0xFF;
        }

        int u16() {
            return (u8() << 8) | u8();
        }

        long u32() {
            return ((long) u16() << 16) | u16();
        }

        /** A domain name in lower case without the final dot, following compression pointers. */
        String name() {
            StringBuilder sb = new StringBuilder();
            int p = pos;
            boolean jumped = false;
            int jumps = 0;
            while (true) {
                if (p >= len) throw new IllegalArgumentException("short name");
                int l = buf[p] & 0xFF;
                if ((l & 0xC0) == 0xC0) {
                    if (p + 1 >= len) throw new IllegalArgumentException("short pointer");
                    int to = ((l & 0x3F) << 8) | (buf[p + 1] & 0xFF);
                    if (!jumped) pos = p + 2;
                    jumped = true;
                    if (++jumps > 64 || to >= len) throw new IllegalArgumentException("bad pointer");
                    p = to;
                    continue;
                }
                if ((l & 0xC0) != 0) throw new IllegalArgumentException("bad label");
                p++;
                if (l == 0) break;
                if (p + l > len) throw new IllegalArgumentException("short label");
                if (!sb.isEmpty()) sb.append('.');
                sb.append(new String(buf, p, l, StandardCharsets.ISO_8859_1));
                p += l;
                if (sb.length() > 255) throw new IllegalArgumentException("long name");
            }
            if (!jumped) pos = p;
            return sb.toString().toLowerCase(Locale.ROOT);
        }
    }

    // ── Names ───────────────────────────────────────────────────

    static String canonical(String host) {
        String h = host.strip().toLowerCase(Locale.ROOT);
        return h.endsWith(".") ? h.substring(0, h.length() - 1) : h;
    }

    /** ASCII labels of 1-63 characters, at most 253 in all (a punycode name is ASCII too). */
    static boolean isValidName(String name) {
        if (name.isEmpty() || name.length() > 253) return false;
        for (String label : name.split("\\.", -1)) {
            if (label.isEmpty() || label.length() > 63) return false;
            for (int i = 0; i < label.length(); i++) {
                char c = label.charAt(i);
                if (c <= ' ' || c >= 0x7F) return false;
            }
        }
        return true;
    }

    static String describe(InetSocketAddress server) {
        String ip = server.getAddress() == null ? server.getHostString() : server.getAddress().getHostAddress();
        String host = ip.indexOf(':') >= 0 ? "[" + ip + "]" : ip;
        return server.getPort() == 53 ? host : host + ":" + server.getPort();
    }

    private static String rcodeName(int rcode) {
        return switch (rcode) {
            case 1 -> "FORMERR";
            case 2 -> "SERVFAIL";
            case 4 -> "NOTIMP";
            case 5 -> "REFUSED";
            default -> "RCODE " + rcode;
        };
    }
}
