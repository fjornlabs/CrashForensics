package com.fjornlabs.crashforensics.incident;

import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.GZIPInputStream;

/**
 * Fetches a log that someone pasted a link to. Any http or https link works; the file behind it is read as text.
 * <p>
 * The panel is staff-only, but a link box that makes the server request any address is still a way to reach services
 * inside the host's network, so every request is guarded:
 * - the host name is resolved here and EVERY address must be public (no loopback, private, link-local, cloud metadata,
 * carrier-grade NAT, multicast, unique-local IPv6, IPv4-mapped forms of those);
 * - the connection is made to that exact checked address (no second DNS lookup, so DNS rebinding cannot swap it);
 * - redirects are followed by hand, at most 4, and every hop is checked again; https never downgrades to http;
 * - 11 MB size cap, 5 s connect, 15 s per read, 25 s in total; no cookies, no credentials, no user:password in links.
 * <p>
 * mclo.gs links (https://mclo.gs/&lt;id&gt;) are fetched from their documented raw address https://api.mclo.gs/1/raw/&lt;id&gt;
 * and pastebin.com/&lt;id&gt; from pastebin.com/raw/&lt;id&gt;, because the address people copy is a web page.
 */
public final class LogFetcher {
    public record Response(int status, String contentType, String location, byte[] body) {
    }

    /**
     * The network part, replaceable in tests. Must connect to {@code pinned} and nothing else.
     */
    public interface Transport {
        Response get(URI uri, InetAddress pinned, int maxBytes) throws IOException;
    }

    /**
     * Name lookup, replaceable in tests.
     */
    public interface Resolver {
        InetAddress[] resolve(String host) throws IOException;
    }

    public record Fetched(String text, String name, boolean truncated, String source) {
    }

    static final int MAX_BYTES = 11_000_000;
    static final int MAX_HOPS = 4;
    private static final Pattern MCLOGS = Pattern.compile("^https?://(?:www\\.)?mclo\\.gs/([A-Za-z0-9]{3,20})/?(?:[?#].*)?$");
    private static final Pattern PASTEBIN = Pattern.compile("^https?://(?:www\\.)?pastebin\\.com/([A-Za-z0-9]{6,12})/?(?:[?#].*)?$");

    private final Transport transport;
    private final Resolver resolver;

    public LogFetcher() {
        this(new SocketTransport(), InetAddress::getAllByName);
    }

    public LogFetcher(Transport transport, Resolver resolver) {
        this.transport = transport;
        this.resolver = resolver;
    }

    /**
     * The address actually requested for a link (paste-site links are rewritten to their raw address).
     */
    public static URI target(String link) {
        String u = UrlCheck.webUrl(link);
        if (u == null) return null;
        Matcher m = MCLOGS.matcher(u);
        if (m.matches()) return URI.create("https://api.mclo.gs/1/raw/" + m.group(1));
        m = PASTEBIN.matcher(u);
        if (m.matches()) return URI.create("https://pastebin.com/raw/" + m.group(1));
        return URI.create(u);
    }

    /**
     * True for an address a server may contact: not loopback, private, link-local, metadata, multicast, CGNAT, unique-local.
     */
    public static boolean isPublic(InetAddress a) {
        if (a.isAnyLocalAddress() || a.isLoopbackAddress() || a.isLinkLocalAddress() || a.isSiteLocalAddress() || a.isMulticastAddress())
            return false;
        byte[] b = a.getAddress();
        if (b.length == 4) {
            int x = b[0] & 0xff, y = b[1] & 0xff;
            if (x == 0 || x >= 240) return false;                       // "this" network, reserved, broadcast
            if (x == 100 && y >= 64 && y <= 127) return false;          // carrier-grade NAT
            if (x == 169 && y == 254) return false;                     // link-local, cloud metadata
            if (x == 192 && y == 0 && (b[2] & 0xff) == 0) return false; // IETF protocol assignments
            if (x == 198 && (y == 18 || y == 19)) return false;         // benchmarking
            return true;
        }
        if (b.length == 16) {
            if ((b[0] & 0xfe) == 0xfc) return false;                    // unique local fc00::/7
            boolean mapped = true;                                      // ::ffff:a.b.c.d and ::a.b.c.d
            for (int i = 0; i < 10; i++) if (b[i] != 0) mapped = false;
            if (mapped && ((b[10] == (byte) 0xff && b[11] == (byte) 0xff) || (b[10] == 0 && b[11] == 0))) {
                try {
                    return isPublic(InetAddress.getByAddress(new byte[]{b[12], b[13], b[14], b[15]}));
                } catch (IOException e) {
                    return false;
                }
            }
            if (b[0] == 0x20 && b[1] == 0x02) return false;             // 6to4 can wrap private v4 addresses
            if (b[0] == 0x00 && b[1] == 0x64 && b[2] == (byte) 0xff && b[3] == (byte) 0x9b) return false; // NAT64
            return true;
        }
        return false;
    }

    public Fetched fetch(String link) {
        URI uri = target(link);
        if (uri == null) throw new Refused("That is not a usable link. It must be a full http:// or https:// address.");
        boolean mclogs = "api.mclo.gs".equals(uri.getHost());
        long deadline = System.currentTimeMillis() + 25_000;
        Response r = null;
        for (int hop = 0; hop <= MAX_HOPS; hop++) {
            if (System.currentTimeMillis() > deadline) throw new Refused("That link took too long to answer.");
            InetAddress pinned = checkedAddress(uri);
            try {
                r = transport.get(uri, pinned, MAX_BYTES);
            } catch (IOException e) {
                throw new Refused("Could not reach " + uri.getHost() + " (" + e.getClass().getSimpleName() + "). Try again, or upload the file.");
            }
            if (r.status() >= 301 && r.status() <= 308 && r.status() != 304 && r.status() != 305 && r.status() != 306) {
                if (hop == MAX_HOPS) throw new Refused("That link redirects too many times.");
                URI next = redirect(uri, r.location());
                if (next == null) throw new Refused("That link redirects somewhere that cannot be used.");
                uri = next;
                continue;
            }
            break;
        }
        String host = uri.getHost();
        if (r.status() == 404 || r.status() == 410)
            throw new Refused("That link was not found. It may have expired or the address is wrong.");
        if (r.status() == 401 || r.status() == 403)
            throw new Refused(host + " does not allow downloading that without signing in.");
        if (r.status() == 429)
            throw new Refused(host + " is rate limiting this server right now. Try again in a minute.");
        if (r.status() != 200) throw new Refused(host + " answered with an error (HTTP " + r.status() + ").");
        String ct = r.contentType() == null ? "" : r.contentType().toLowerCase();
        if (mclogs && ct.startsWith("application/json"))
            throw new Refused("mclo.gs did not return a log for that link.");

        byte[] body = r.body();
        boolean cut = body.length >= MAX_BYTES;
        if (body.length >= 2 && (body[0] & 0xff) == 0x1f && (body[1] & 0xff) == 0x8b) {
            try (GZIPInputStream in = new GZIPInputStream(new ByteArrayInputStream(body))) {
                byte[] out = in.readNBytes(MAX_BYTES);
                cut = cut || out.length >= MAX_BYTES;
                body = out;
            } catch (IOException e) {
                throw new Refused("That file looks gzip-compressed but could not be unpacked.");
            }
        } else if (body.length >= 4 && body[0] == 'P' && body[1] == 'K' && body[2] == 3 && body[3] == 4) {
            throw new Refused("That link is a zip archive. Unzip it and upload the log file instead.");
        }
        int probe = Math.min(body.length, 8000);
        for (int i = 0; i < probe; i++)
            if (body[i] == 0) throw new Refused("That link is a binary file, not a text log.");
        String text = new String(body, StandardCharsets.UTF_8);
        String head = text.substring(0, Math.min(text.length(), 300)).stripLeading().toLowerCase();
        if (ct.startsWith("text/html") || head.startsWith("<!doctype html") || head.startsWith("<html"))
            throw new Refused("That link is a web page, not the log file itself. Open the page's \"raw\" or \"download\" link and paste that.");
        if (text.isBlank()) throw new Refused("That link returned an empty file.");
        if (text.length() > IncidentStore.MAX_LOG_CHARS) {
            text = Text.tail(text, IncidentStore.MAX_LOG_CHARS);
            cut = true;
        }
        return new Fetched(text, nameFor(uri, mclogs), cut, mclogs ? "mclo.gs link" : "link: " + host);
    }

    private static String nameFor(URI uri, boolean mclogs) {
        String path = uri.getPath() == null ? "" : uri.getPath();
        String last = path.substring(path.lastIndexOf('/') + 1);
        if (mclogs) return "mclogs_" + last + ".log";
        if (last.isEmpty()) last = uri.getHost() + ".log";
        return Text.label(last, "link.log");
    }

    private InetAddress checkedAddress(URI uri) {
        String host = uri.getHost();
        if (host == null) throw new Refused("That is not a usable link.");
        InetAddress[] all;
        try {
            all = resolver.resolve(host);
        } catch (IOException e) {
            throw new Refused("Could not find the server " + host + ".");
        }
        if (all == null || all.length == 0) throw new Refused("Could not find the server " + host + ".");
        for (InetAddress a : all)
            if (!isPublic(a))
                throw new Refused("That link points to a private or internal address, which this server will not contact.");
        return all[0];
    }

    private static URI redirect(URI from, String location) {
        if (location == null || location.isBlank()) return null;
        try {
            URI next = from.resolve(location.strip());
            String safe = UrlCheck.webUrl(next.toString());
            if (safe == null) return null;
            URI n = URI.create(safe);
            if ("https".equalsIgnoreCase(from.getScheme()) && !"https".equalsIgnoreCase(n.getScheme()))
                return null; // no downgrade
            return n;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * Plain sockets so the connection goes to the checked address; HTTP/1.1, no compression, one request per connection.
     */
    static final class SocketTransport implements Transport {
        @Override
        public Response get(URI uri, InetAddress pinned, int maxBytes) throws IOException {
            boolean tls = "https".equalsIgnoreCase(uri.getScheme());
            int port = uri.getPort() > 0 ? uri.getPort() : (tls ? 443 : 80);
            String host = uri.getHost();
            long deadline = System.currentTimeMillis() + 25_000;
            Socket plain = new Socket();
            try {
                plain.connect(new InetSocketAddress(pinned, port), 5000);
                plain.setSoTimeout(15_000);
                Socket s = plain;
                if (tls) {
                    SSLSocket ssl = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault()).createSocket(plain, host, port, true);
                    SSLParameters p = ssl.getSSLParameters();
                    p.setEndpointIdentificationAlgorithm("HTTPS"); // the certificate must match the host name
                    p.setServerNames(List.of(new SNIHostName(host)));
                    ssl.setSSLParameters(p);
                    ssl.startHandshake();
                    s = ssl;
                }
                String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
                if (uri.getRawQuery() != null) path += "?" + uri.getRawQuery();
                boolean defPort = uri.getPort() <= 0 || (tls && port == 443) || (!tls && port == 80);
                String req = "GET " + path + " HTTP/1.1\r\nHost: " + host + (defPort ? "" : ":" + port) + "\r\n"
                        + "User-Agent: CrashForensics\r\nAccept: text/plain, */*\r\nAccept-Encoding: identity\r\nConnection: close\r\n\r\n";
                s.getOutputStream().write(req.getBytes(StandardCharsets.US_ASCII));
                s.getOutputStream().flush();
                return read(s.getInputStream(), maxBytes, deadline);
            } finally {
                try {
                    plain.close();
                } catch (IOException ignored) {
                }
            }
        }

        static Response read(InputStream in, int maxBytes, long deadline) throws IOException {
            String status = line(in);
            String[] sp = status.split(" ", 3);
            if (sp.length < 2 || !sp[0].startsWith("HTTP/")) throw new IOException("bad response");
            int code;
            try {
                code = Integer.parseInt(sp[1].trim());
            } catch (NumberFormatException e) {
                throw new IOException("bad status");
            }
            String ct = "", loc = "", te = "";
            long len = -1;
            for (int i = 0; i < 100; i++) {
                String h = line(in);
                if (h.isEmpty()) break;
                int c = h.indexOf(':');
                if (c < 0) continue;
                String k = h.substring(0, c).trim().toLowerCase(), v = h.substring(c + 1).trim();
                switch (k) {
                    case "content-type" -> ct = v;
                    case "location" -> loc = v;
                    case "transfer-encoding" -> te = v.toLowerCase();
                    case "content-length" -> {
                        try {
                            len = Long.parseLong(v);
                        } catch (NumberFormatException ignored) {
                        }
                    }
                    default -> {
                    }
                }
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            if (te.contains("chunked")) {
                while (out.size() < maxBytes) {
                    if (System.currentTimeMillis() > deadline) throw new IOException("too slow");
                    String sz = line(in);
                    int semi = sz.indexOf(';');
                    if (semi >= 0) sz = sz.substring(0, semi);
                    int n;
                    try {
                        n = Integer.parseInt(sz.trim(), 16);
                    } catch (NumberFormatException e) {
                        throw new IOException("bad chunk");
                    }
                    if (n == 0) break;
                    int left = Math.min(n, maxBytes - out.size());
                    out.write(in.readNBytes(left));
                    if (left < n) break;
                    line(in);
                }
            } else {
                long want = len >= 0 ? Math.min(len, maxBytes) : maxBytes;
                byte[] buf = new byte[16384];
                while (out.size() < want) {
                    if (System.currentTimeMillis() > deadline) throw new IOException("too slow");
                    int n = in.read(buf, 0, (int) Math.min(buf.length, want - out.size()));
                    if (n < 0) break;
                    out.write(buf, 0, n);
                }
            }
            return new Response(code, ct, loc, out.toByteArray());
        }

        private static String line(InputStream in) throws IOException {
            StringBuilder sb = new StringBuilder();
            int c;
            while ((c = in.read()) >= 0) {
                if (c == '\n') break;
                if (c != '\r') sb.append((char) c);
                if (sb.length() > 16384) throw new IOException("line too long");
            }
            if (c < 0 && sb.length() == 0) throw new IOException("closed");
            return sb.toString();
        }
    }
}
