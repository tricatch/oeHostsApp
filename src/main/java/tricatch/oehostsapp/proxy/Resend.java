package tricatch.oehostsapp.proxy;

import tricatch.oe.proxy.ReverseProxyServer;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.TrustManagerFactory;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Sends a captured request once more, the way it came: to the embedded reverse proxy (HTTPS) or to
 * the proxy service (plain HTTP) on this PC. So the hosts profiles, vhosts and Rewrite rules of now
 * apply, and the Network tab records it like any other request; the answer is read and dropped here.
 *
 * <p>The request is written by hand rather than with {@code HttpClient}, which refuses some headers,
 * adds its own and loses their order.
 */
public final class Resend {

    private static final int CONNECT_TIMEOUT_MS = 5_000;
    /** As long as the SSL proxy waits for a server. */
    private static final int READ_TIMEOUT_MS = 300_000;

    private Resend() {}

    /** Sends it and waits for the end of the answer; an exception means no answer came. Not for the event thread. */
    public static void send(Captured x) throws IOException {
        InetAddress loopback = InetAddress.getByAddress(new byte[]{127, 0, 0, 1});
        int port = x.forward() ? ForwardProxy.port() : ReverseProxyServer.getConfig().getHttps().getPort();
        try (Socket tcp = new Socket()) {
            tcp.connect(new InetSocketAddress(loopback, port), CONNECT_TIMEOUT_MS);
            tcp.setSoTimeout(READ_TIMEOUT_MS);
            if (x.forward()) {
                exchange(tcp, x);
            } else {
                try (SSLSocket tls = tls(tcp, x)) {
                    exchange(tls, x);
                }
            }
        }
    }

    private static void exchange(Socket s, Captured x) throws IOException {
        s.getOutputStream().write(bytes(x));
        s.getOutputStream().flush();
        readAnswer(new BufferedInputStream(s.getInputStream()), "HEAD".equals(x.method()));
    }

    /**
     * Reads one answer to its end and drops it. The end is found by its framing: the proxy service
     * keeps the connection open whatever the request's {@code Connection} says. Throws only when no
     * answer came; how one that began ends is the recording's matter.
     */
    static void readAnswer(InputStream in, boolean head) throws IOException {
        List<String> lines = head(in);
        try {
            while (lines.get(0).matches("HTTP/\\S+ 1\\d\\d.*")) lines = head(in); // 100, 103: the answer follows
            if (head || lines.get(0).matches("HTTP/\\S+ (204|304).*")) return;
            String coding = ProxyMonitor.header(lines, "Transfer-Encoding");
            String length = ProxyMonitor.header(lines, "Content-Length");
            if (coding != null && coding.toLowerCase(Locale.ROOT).contains("chunked")) {
                for (long n; (n = Long.parseLong(line(in).split(";")[0].strip(), 16)) > 0; ) {
                    in.skipNBytes(n);
                    line(in);
                }
                while (!line(in).isEmpty()) { /* trailers */ }
            } else if (length != null) {
                in.skipNBytes(Long.parseLong(length.strip()));
            } else {
                in.transferTo(OutputStream.nullOutputStream());
            }
        } catch (IOException | NumberFormatException e) {
            // cut short
        }
    }

    private static List<String> head(InputStream in) throws IOException {
        List<String> lines = new ArrayList<>();
        for (String l; !(l = line(in)).isEmpty(); ) lines.add(l);
        if (lines.isEmpty()) throw new IOException("no answer");
        return lines;
    }

    private static String line(InputStream in) throws IOException {
        StringBuilder b = new StringBuilder();
        for (int c; (c = in.read()) != '\n'; ) {
            if (c < 0) throw new EOFException("closed without an answer");
            if (c != '\r') b.append((char) c);
        }
        return b.toString();
    }

    /** The request to send: as it was received, unless only the changed body is known (then that one's headers, still with the URL received: the rules apply again). */
    static byte[] bytes(Captured x) {
        boolean body = x.requestBody() != null && x.requestBody().length > 0;
        List<String> lines = x.original() != null && !body ? x.original() : x.request();
        StringBuilder head = new StringBuilder((x.original() != null ? x.original() : lines).get(0)).append("\r\n");
        for (String[] h : Captured.ownHeaders(lines)) head.append(h[0]).append(": ").append(h[1]).append("\r\n");
        String length = ProxyMonitor.header(lines, "Content-Length");
        if (body || length != null || ProxyMonitor.header(lines, "Transfer-Encoding") != null) {
            head.append("Content-Length: ").append(body ? x.requestBody().length : 0).append("\r\n");
        }
        head.append("Connection: close\r\n\r\n");
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.writeBytes(head.toString().getBytes(StandardCharsets.UTF_8));
        if (body) out.writeBytes(x.requestBody());
        return out.toByteArray();
    }

    /** TLS to the reverse proxy for the request's host; its certificate comes from this app's CA. */
    private static SSLSocket tls(Socket tcp, Captured x) throws IOException {
        String host = x.host().toLowerCase(Locale.ROOT);
        try {
            X509Certificate ca = Ca.read(ProxyRuntime.caCert());
            if (ca == null) throw new IOException("no CA certificate");
            KeyStore trusted = KeyStore.getInstance(KeyStore.getDefaultType());
            trusted.load(null, null);
            trusted.setCertificateEntry("ca", ca);
            TrustManagerFactory trust = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trust.init(trusted);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, trust.getTrustManagers(), null);
            SSLSocket s = (SSLSocket) context.getSocketFactory().createSocket(tcp, host, tcp.getPort(), true);
            SSLParameters p = s.getSSLParameters();
            if (SslRules.normalize(host) != null) p.setServerNames(List.of(new SNIHostName(host)));
            s.setSSLParameters(p);
            s.startHandshake();
            return s;
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IOException(e);
        }
    }
}
