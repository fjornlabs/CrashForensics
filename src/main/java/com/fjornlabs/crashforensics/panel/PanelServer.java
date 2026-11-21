package com.fjornlabs.crashforensics.panel;

import com.fjornlabs.crashforensics.core.IncidentView;
import com.fjornlabs.crashforensics.core.SeverityRater;
import com.fjornlabs.crashforensics.incident.IncidentService;
import com.fjornlabs.crashforensics.incident.IncidentStore;
import com.fjornlabs.crashforensics.incident.Refused;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsServer;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Base64;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Staff panel on com.sun.net.httpserver (HTTPS if a keystore is configured). No Minecraft classes.
 *
 * Two ways to authenticate, both with a token in a custom header (so a web page cannot forge a request):
 *  - PERSONAL link token (LinkStore): tied to one player; teleports run as that player.
 *  - SHARED token (tokens.json): the same for everyone; it can analyze and manage notes, logs and ticket links (credited "staff") but never teleport.
 * Meant to be reachable from outside (port forwarding), so: wrong tokens lock out the sender's address for a minute
 * (per address, never global), Host and Origin are checked, static pages carry a strict CSP, bodies are capped,
 * and nothing here touches game state.
 * Plain HTTP exposes tokens to anyone on the network path; configure a keystore for HTTPS.
 */
public final class PanelServer {
    public record Config(String bind, int port, List<String> allowedHosts, String publicUrl,
                         boolean sharedTokenActions, Path tlsKeystore, String tlsPassword,
                         boolean uploadEnabled, int uploadMaxPerHour, int uploadMaxKb) {
        /** Without the companion upload endpoint. */
        public Config(String bind, int port, List<String> allowedHosts, String publicUrl, boolean sharedTokenActions, Path tlsKeystore, String tlsPassword) {
            this(bind, port, allowedHosts, publicUrl, sharedTokenActions, tlsKeystore, tlsPassword, false, 6, 4096);
        }
    }

    static final int MAX_BODY = 4096;            // buttons and small forms
    static final int MAX_TEXT_BODY = 32 * 1024;  // notes
    static final int MAX_BIG_BODY = 20 * 1024 * 1024; // pasted or uploaded logs (the service keeps the last 8 MB of characters)
    private static final Pattern DIM = Pattern.compile("[a-z0-9_.-]{1,40}:[a-z0-9_./-]{1,60}");
    private static final Pattern IPV4 = Pattern.compile("\\d{1,3}(\\.\\d{1,3}){3}");
    private static final int MAX_CHUNK = 1_875_000;
    private static final int MAX_INCIDENT_ROWS = 500;
    private static final int MAX_TRACKED_ADDRESSES = 1_000;

    private final HttpServer http;
    private final boolean tls;
    private final PanelHost host;
    private final LinkStore links;
    private final IncidentService incidents;
    private final java.util.concurrent.Semaphore bigSlot = new java.util.concurrent.Semaphore(1); // one large upload at a time (memory)
    private final boolean sharedActions;
    private final byte[] token;
    private final Set<String> allowedHosts = new HashSet<>();
    private final Map<String, byte[]> statics = new HashMap<>();
    // per remote address; memory only, never logged
    private final Map<String, Deque<Long>> failures = new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Deque<Long>> e) { return size() > MAX_TRACKED_ADDRESSES; }
    };
    private final Map<String, Long> lockedUntil = new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Long> e) { return size() > MAX_TRACKED_ADDRESSES; }
    };
    private final Consumer<String> log;
    private byte[] uploadToken;                       // null = companion uploads are off
    private int uploadMaxPerHour = 6, uploadMaxBytes = 4096 * 1024;
    private final java.util.concurrent.Semaphore uploadSlot = new java.util.concurrent.Semaphore(1);
    private final Map<String, Deque<Long>> uploads = new LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Deque<Long>> e) { return size() > MAX_TRACKED_ADDRESSES; }
    };

    private PanelServer(HttpServer http, boolean tls, PanelHost host, LinkStore links, IncidentService incidents, String token, Config c, Consumer<String> log) {
        this.http = http; this.incidents = incidents; this.tls = tls; this.host = host; this.links = links; this.sharedActions = c.sharedTokenActions();
        this.token = token.getBytes(StandardCharsets.UTF_8); this.log = log;
        allowedHosts.addAll(List.of("localhost"));
        for (String h : c.allowedHosts()) allowedHosts.add(h.toLowerCase(Locale.ROOT));
        if (c.publicUrl() != null && !c.publicUrl().isBlank()) {
            try { String h = URI.create(c.publicUrl()).getHost(); if (h != null) allowedHosts.add(h.toLowerCase(Locale.ROOT)); } catch (RuntimeException ignored) { }
        }
        for (String f : List.of("index.html", "app.js", "style.css")) {
            try (InputStream in = PanelServer.class.getResourceAsStream("/crashforensics-panel/" + f)) {
                if (in != null) statics.put(f, in.readAllBytes());
                else log.accept("panel file missing from the jar: " + f);
            } catch (IOException e) {
                log.accept("could not read panel file " + f);
            }
        }
    }

    /** @throws IOException if the port is taken or the keystore is unusable (the caller logs it and carries on) */
    public static PanelServer start(Config c, PanelHost host, LinkStore links, IncidentService incidents, Path tokensFile, Consumer<String> log) throws IOException {
        InetAddress addr = InetAddress.getByName(c.bind());
        TokenFile.Tokens tokens = TokenFile.loadOrCreate(tokensFile, log);
        String token = tokens.panel();
        HttpServer h;
        boolean tls = c.tlsKeystore() != null;
        if (tls) {
            HttpsServer hs = HttpsServer.create(new InetSocketAddress(addr, c.port()), 16);
            hs.setHttpsConfigurator(new HttpsConfigurator(sslContext(c.tlsKeystore(), c.tlsPassword())));
            h = hs;
        } else {
            h = HttpServer.create(new InetSocketAddress(addr, c.port()), 16);
        }
        PanelServer s = new PanelServer(h, tls, host, links, incidents, token, c, log);
        if (c.uploadEnabled()) {
            s.uploadToken = tokens.upload().getBytes(StandardCharsets.UTF_8);
            s.uploadMaxPerHour = Math.max(1, c.uploadMaxPerHour());
            s.uploadMaxBytes = Math.max(64, c.uploadMaxKb()) * 1024;
        }
        h.createContext("/", s::handle);
        h.setExecutor(new ThreadPoolExecutor(4, 4, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(16), r -> {
            Thread t = new Thread(r, "CrashForensics-Panel");
            t.setDaemon(true);
            return t;
        }, new ThreadPoolExecutor.CallerRunsPolicy()));
        h.start();
        if (!tls && !addr.isLoopbackAddress())
            log.accept("this panel is reachable over plain HTTP: anyone on the network path can read tokens. Set panelTlsKeystore for HTTPS.");
        return s;
    }

    private static SSLContext sslContext(Path keystore, String password) throws IOException {
        try {
            char[] pw = password == null ? new char[0] : password.toCharArray();
            KeyStore ks = KeyStore.getInstance(keystore.toFile(), pw);
            KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            kmf.init(ks, pw);
            SSLContext ctx = SSLContext.getInstance("TLS");
            ctx.init(kmf.getKeyManagers(), null, null);
            return ctx;
        } catch (GeneralSecurityException | RuntimeException e) {
            throw new IOException("could not load the HTTPS keystore (" + e.getClass().getSimpleName() + "): check panelTlsKeystore and its password");
        }
    }

    public void stop() { http.stop(0); }

    public int port() { return http.getAddress().getPort(); }

    public boolean tls() { return tls; }

    // ---------------------------------------------------------------- request handling

    private void handle(HttpExchange ex) throws IOException {
        try {
            addSecurityHeaders(ex.getResponseHeaders());
            if (!hostAllowed(ex)) { send(ex, 403, "text/plain", "forbidden host"); return; }
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            if (!path.startsWith("/api/")) {
                if (!method.equals("GET")) { send(ex, 405, "text/plain", "method not allowed"); return; }
                String f = path.equals("/") ? "index.html" : path.substring(1);
                byte[] b = statics.get(f);
                if (b == null) { send(ex, 404, "text/plain", "not found"); return; }
                send(ex, 200, f.endsWith(".js") ? "text/javascript; charset=utf-8" : f.endsWith(".css") ? "text/css; charset=utf-8" : "text/html; charset=utf-8", b);
                return;
            }
            if (path.equals("/api/client-upload")) { clientUpload(ex, false); return; }
            if (path.equals("/api/client-mods")) { clientUpload(ex, true); return; }
            if (method.equals("POST") && !originOk(ex)) { send(ex, 403, "text/plain", "bad origin"); return; }
            Auth auth = authenticate(ex);
            if (auth.status() == 429) { send(ex, 429, "text/plain", "too many failed attempts from your address; wait a minute"); return; }
            if (auth.status() != 200) { send(ex, 401, "text/plain", "token required"); return; }
            switch (path) {
                case "/api/state": if (need(ex, "GET")) json(ex, 200, state(auth)); break;
                case "/api/incident": if (need(ex, "GET")) incident(ex); break;
                case "/api/stats": if (need(ex, "GET")) json(ex, 200, stats()); break;
                case "/api/mods": if (need(ex, "GET")) json(ex, 200, host.modsJson()); break;
                case "/api/tp": if (need(ex, "POST") && mayAct(ex, auth)) tp(ex, auth.link()); break;
                case "/api/suspect/dismiss": if (need(ex, "POST") && mayAct(ex, auth)) suspectChange(ex, auth, true); break;
                case "/api/suspect/restore": if (need(ex, "POST") && mayAct(ex, auth)) suspectChange(ex, auth, false); break;
                case "/api/analyze": if (need(ex, "POST") && mayAct(ex, auth)) analyze(ex); break;
                case "/api/ticket": if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "ticket"); break;
                case "/api/ticket/remove": if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "ticket-remove"); break;
                case "/api/status": if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "status"); break;
                case "/api/severity": if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "severity"); break;
                case "/api/rules/save": if (need(ex, "POST") && mayAct(ex, auth)) ruleChange(ex, auth, "save"); break;
                case "/api/rules/delete": if (need(ex, "POST") && mayAct(ex, auth)) ruleChange(ex, auth, "delete"); break;
                case "/api/rules/disable": if (need(ex, "POST") && mayAct(ex, auth)) ruleChange(ex, auth, "disable"); break;
                case "/api/rules/test": if (need(ex, "POST") && mayAct(ex, auth)) ruleChange(ex, auth, "test"); break;
                case "/api/rules": if (need(ex, "GET")) json(ex, 200, incidents.rulesJson()); break;
                case "/api/rules/unmatched": if (need(ex, "GET")) json(ex, 200, incidents.unmatchedJson(host.incidents())); break;
                case "/api/note": if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_TEXT_BODY, "note"); break;
                case "/api/note/edit": if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_TEXT_BODY, "note-edit"); break;
                case "/api/note/delete": if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "note-delete"); break;
                case "/api/log/download": if (need(ex, "GET")) logDownload(ex); break;
                case "/api/log": if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BIG_BODY, "log"); break;
                case "/api/log/link": if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "log-link"); break;
                case "/api/log/remove": if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "log-remove"); break;
                case "/api/fix": if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "fix"); break;
                case "/api/incident/delete": if (need(ex, "POST") && mayAct(ex, auth)) deleteIncident(ex, auth); break;
                case "/api/fix/worked": if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "fix-worked"); break;
                case "/api/fixes": if (need(ex, "GET")) json(ex, 200, incidents.fixesJson()); break;
                case "/api/fixes/remove": if (need(ex, "POST") && mayAct(ex, auth)) removeFix(ex, auth); break;
                case "/api/fixes/edit": if (need(ex, "POST") && mayAct(ex, auth)) editFix(ex, auth); break;
                case "/api/log/reanalyze": if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "log-reanalyze"); break;
                case "/api/logout": if (need(ex, "POST")) {
                    if (auth.link() != null) links.revoke(auth.link().id());
                    json(ex, 200, msg("Signed out."));
                } break;
                default: send(ex, 404, "text/plain", "not found");
            }
        } catch (Refused r) {
            try { json(ex, 400, msg(r.getMessage())); } catch (IOException | RuntimeException ignored) { }
        } catch (RuntimeException e) {
            log.accept("panel request failed: " + e.getClass().getSimpleName());
            try { send(ex, 500, "text/plain", "internal error"); } catch (RuntimeException ignored) { }
        } finally {
            ex.close();
        }
    }

    private boolean need(HttpExchange ex, String method) throws IOException {
        if (ex.getRequestMethod().equals(method)) return true;
        send(ex, 405, "text/plain", "method not allowed");
        return false;
    }

    /** Accepts localhost, any IP address, the public host and configured names; rejects other names (DNS-rebinding pages). */
    private boolean hostAllowed(HttpExchange ex) {
        String h = ex.getRequestHeaders().getFirst("Host");
        if (h == null) return false;
        h = h.toLowerCase(Locale.ROOT);
        String name;
        if (h.startsWith("[")) {
            int e = h.indexOf(']');
            if (e < 0) return false;
            return true; // IPv6 literal
        } else {
            int c = h.indexOf(':');
            name = c >= 0 ? h.substring(0, c) : h;
        }
        return allowedHosts.contains(name) || IPV4.matcher(name).matches();
    }

    private boolean originOk(HttpExchange ex) {
        String o = ex.getRequestHeaders().getFirst("Origin");
        if (o == null) return true; // non-browser client; it still needs a token
        String h = ex.getRequestHeaders().getFirst("Host");
        return h != null && (o.equals("http://" + h) || o.equals("https://" + h));
    }

    private record Auth(int status, LinkStore.Link link) {}

    /** 200 ok (link is null for the shared token), 401 missing/wrong, 429 this address is locked. */
    private synchronized Auth authenticate(HttpExchange ex) {
        long now = System.currentTimeMillis();
        String ip = ex.getRemoteAddress().getAddress().getHostAddress();
        Long until = lockedUntil.get(ip);
        if (until != null && now < until) return new Auth(429, null);
        String t = ex.getRequestHeaders().getFirst("X-Panel-Token");
        if (t != null && MessageDigest.isEqual(token, t.getBytes(StandardCharsets.UTF_8))) return new Auth(200, null);
        if (t != null) {
            LinkStore.Link l = links.lookup(t);
            if (l != null) return new Auth(200, l);
            // a wrong token counts against this address only; a missing one is just the page loading
            Deque<Long> q = failures.computeIfAbsent(ip, k -> new ArrayDeque<>());
            q.addLast(now);
            while (!q.isEmpty() && now - q.peekFirst() > 60_000) q.pollFirst();
            if (q.size() >= 5) { lockedUntil.put(ip, now + 60_000); failures.remove(ip); return new Auth(429, null); }
        }
        return new Auth(401, null);
    }

    /** Actions need actions enabled and, for the shared token, the shared-token setting. There is no per-minute limit. */
    private boolean mayAct(HttpExchange ex, Auth auth) throws IOException {
        if (!host.actionsEnabled()) { json(ex, 403, msg("Actions are disabled in config (panelActionsEnabled).")); return false; }
        if (auth.link() == null && !sharedActions) { json(ex, 403, msg("Actions with the shared token are off. Use your personal link: /forensics panel in game.")); return false; }
        return true;
    }

    private static void addSecurityHeaders(Headers h) {
        h.set("Content-Security-Policy", "default-src 'none'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src data:; base-uri 'none'; form-action 'none'; frame-ancestors 'none'");
        h.set("X-Content-Type-Options", "nosniff");
        h.set("X-Frame-Options", "DENY");
        h.set("Referrer-Policy", "no-referrer");
        h.set("Cache-Control", "no-store");
    }

    // ---------------------------------------------------------------- endpoints

    /** Charts and the health grade. Reads snapshots only. */
    private JsonObject stats() {
        long now = System.currentTimeMillis();
        List<com.fjornlabs.crashforensics.core.ServerStats.Sample> samples = host.statsSamples();
        JsonArray rows = new JsonArray();
        for (var s : samples) {
            JsonArray a = new JsonArray();
            a.add(s.t()); a.add(Math.round(s.tps() * 10) / 10.0); a.add(Math.round(s.mspt() * 10) / 10.0); a.add(s.players()); a.add(s.heapUsedMb()); a.add(s.heapMaxMb());
            rows.add(a);
        }
        int inc24 = 0;
        for (IncidentView v : host.incidents()) if (now - v.timeMs() <= 24 * 3_600_000L) inc24++;
        int high = 0, crit = 0;
        String sj = host.suspectsJson();
        try {
            if (sj != null && !sj.isBlank()) {
                com.fjornlabs.crashforensics.incident.IncidentRating rc = new com.fjornlabs.crashforensics.incident.IncidentRating(JsonParser.parseString(sj), List.of(), incidents::analysisRank);
                for (String k : new String[] {"chunkPeaks", "repeatSpots"}) {
                    if (!(rc.suspects() instanceof JsonObject so) || !(so.get(k) instanceof JsonArray arr)) continue;
                    for (JsonElement e : arr) if (e instanceof JsonObject p && p.has("sev")) { String s = p.get("sev").getAsString(); if (s.equals("critical")) crit++; else if (s.equals("high")) high++; }
                }
            }
        } catch (RuntimeException ignored) { }
        var h = com.fjornlabs.crashforensics.core.HealthGrade.compute(samples, now, inc24, high, crit);
        JsonObject o = new JsonObject();
        o.add("samples", rows);
        JsonObject g = new JsonObject();
        g.addProperty("grade", h.grade()); g.addProperty("score", h.score()); g.addProperty("label", h.label()); g.addProperty("advice", h.advice());
        JsonArray rs = new JsonArray(); h.reasons().forEach(rs::add);
        g.add("reasons", rs);
        o.add("health", g);
        return o;
    }

    private JsonObject state(Auth auth) {
        JsonObject o = new JsonObject();
        JsonObject me = new JsonObject();
        boolean personal = auth.link() != null;
        me.addProperty("role", personal ? "staff" : "shared");
        me.addProperty("canAct", host.actionsEnabled() && (personal || sharedActions));
        me.addProperty("canTeleport", personal && host.actionsEnabled());
        me.addProperty("encrypted", tls);
        if (personal) {
            me.addProperty("name", auth.link().name());
            if (auth.link().expiresMs() > 0) me.addProperty("expiresInMs", Math.max(0, auth.link().expiresMs() - System.currentTimeMillis()));
        }
        o.add("me", me);
        PanelHost.Live live = host.live();
        o.addProperty("now", System.currentTimeMillis());
        JsonObject l = new JsonObject();
        if (live != null) {
            l.addProperty("msptAvg", Math.round(live.msptAvg() * 10) / 10.0);
            l.addProperty("ageMs", System.currentTimeMillis() - live.timeMs());
            JsonArray names = new JsonArray();
            for (PanelHost.Who w : live.players()) names.add(w.name());
            l.add("players", names);
        }
        o.add("live", l);
        o.addProperty("status", host.statusLine());
        String sj = host.suspectsJson();
        JsonElement sus = null;
        try { if (sj != null && !sj.isBlank()) sus = JsonParser.parseString(sj); } catch (RuntimeException ignored) { }
        com.fjornlabs.crashforensics.incident.IncidentRating rc = new com.fjornlabs.crashforensics.incident.IncidentRating(sus, host.incidents(), incidents::analysisRank);
        o.add("suspects", sus);
        o.add("dismissed", host.dismissedSuspects());
        JsonArray inc = new JsonArray();
        List<IncidentView> views = host.incidents();
        for (int i = views.size() - 1; i >= Math.max(0, views.size() - MAX_INCIDENT_ROWS); i--) {
            IncidentView v = views.get(i);
            JsonObject r = new JsonObject();
            r.addProperty("id", v.id());
            r.addProperty("timeMs", v.timeMs());
            r.addProperty("name", v.name());
            r.addProperty("category", v.category());
            r.addProperty("sessionMs", v.sessionMs());
            IncidentStore.Counts c = incidents.counts(v.id());
            r.addProperty("status", incidents.status(v.id()));
            r.addProperty("severity", incidents.severityOverride(v.id()));
            r.addProperty("autoSeverity", rc.rate(v).severity());
            r.addProperty("tickets", c.links());
            r.addProperty("notes", c.notes());
            r.addProperty("logs", c.logs());
            if (v.lastDim() != null) { r.addProperty("lastDim", v.lastDim()); r.addProperty("lastCx", v.lastCx()); r.addProperty("lastCz", v.lastCz()); }
            inc.add(r);
        }
        o.add("incidents", inc);
        return o;
    }

    /** Raw text of one attached log. Read-only, so any signed-in login may fetch it. Sent as plain text, never rendered by the browser. */
    private void logDownload(HttpExchange ex) throws IOException {
        String q = ex.getRequestURI().getRawQuery();
        String id = null, file = null;
        if (q != null) for (String part : q.split("&")) {
            if (part.startsWith("id=")) id = java.net.URLDecoder.decode(part.substring(3), StandardCharsets.UTF_8);
            else if (part.startsWith("file=")) file = java.net.URLDecoder.decode(part.substring(5), StandardCharsets.UTF_8);
        }
        if (!IncidentStore.validId(id)) { json(ex, 400, msg("bad incident name")); return; }
        String text = incidents.logText(id, file);
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        send(ex, 200, "text/plain; charset=utf-8", text);
    }

    private void incident(HttpExchange ex) throws IOException {
        String q = ex.getRequestURI().getRawQuery();
        String id = null;
        if (q != null) for (String part : q.split("&")) if (part.startsWith("id=")) id = java.net.URLDecoder.decode(part.substring(3), StandardCharsets.UTF_8);
        if (!IncidentStore.validId(id)) { json(ex, 400, msg("bad incident name")); return; }
        JsonObject d = incidents.detail(id);
        for (IncidentView v : host.incidents()) {
            if (!v.id().equals(id)) continue;
            SeverityRater.Rating r = new com.fjornlabs.crashforensics.incident.IncidentRating(suspectsOf(host.suspectsJson()), host.incidents(), incidents::analysisRank).rate(v);
            JsonObject auto = new JsonObject();
            auto.addProperty("severity", r.severity());
            JsonArray why = new JsonArray();
            r.reasons().forEach(why::add);
            auto.add("reasons", why);
            d.add("autoSeverity", auto);
            break;
        }
        json(ex, 200, d);
    }

    private static JsonElement suspectsOf(String sj) {
        try { return sj != null && !sj.isBlank() ? JsonParser.parseString(sj) : null; } catch (RuntimeException e) { return null; }
    }


    private void tp(HttpExchange ex, LinkStore.Link link) throws IOException {
        if (link == null) { json(ex, 403, msg("Teleports need your personal link: run /forensics panel in game.")); return; }
        JsonObject b = body(ex, MAX_BODY);
        if (b == null) return;
        String dim = text(b, "dim");
        if (!DIM.matcher(dim).matches()) { json(ex, 400, msg("bad dimension")); return; }
        int cx, cz;
        try { cx = b.get("cx").getAsInt(); cz = b.get("cz").getAsInt(); } catch (RuntimeException e) { json(ex, 400, msg("cx and cz must be whole numbers")); return; }
        if (Math.abs(cx) > MAX_CHUNK || Math.abs(cz) > MAX_CHUNK) { json(ex, 400, msg("chunk out of range")); return; }
        json(ex, 200, msg(host.requestTeleport(link.id(), dim, cx * 16 + 8, cz * 16 + 8)));
    }

    /** Standalone analysis: pasted text, a link, or the server's own latest.log / newest crash report. Nothing is stored. */
    private void analyze(HttpExchange ex) throws IOException {
        JsonObject b = body(ex, MAX_BIG_BODY);
        if (b == null) return;
        if (!bigSlot.tryAcquire()) { json(ex, 429, msg("Another large request is being processed. Try again in a moment.")); return; }
        try {
            JsonObject result;
            if (b.has("url")) result = incidents.analyzeUrl(text(b, "url"));
            else if (b.has("server")) result = incidents.analyzeServer(text(b, "server"));
            else result = incidents.analyzeText(text(b, "text"), text(b, "name"));
            json(ex, 200, result);
        } finally {
            bigSlot.release();
        }
    }

    /** Every change to one incident (notes, ticket links, attached logs). Credited to the personal link's name, or "staff" for the shared token. */
    private void change(HttpExchange ex, Auth auth, int maxBody, String what) throws IOException {
        JsonObject b = body(ex, maxBody);
        if (b == null) return;
        String id = text(b, "id");
        if (!IncidentStore.validId(id)) { json(ex, 400, msg("bad incident name")); return; }
        String by = auth.link() != null ? auth.link().name() : "staff";
        String message;
        boolean big = what.equals("log");
        if (big && !bigSlot.tryAcquire()) { json(ex, 429, msg("Another large request is being processed. Try again in a moment.")); return; }
        try {
            switch (what) {
                case "ticket" -> { incidents.addLink(id, text(b, "url"), by); message = "Link added."; }
                case "ticket-remove" -> { incidents.removeLink(id, text(b, "url")); message = "Link removed."; }
                case "status" -> { incidents.setStatus(id, text(b, "status"), by); message = "Status changed."; }
                case "severity" -> { incidents.setSeverity(id, text(b, "severity"), by); message = "Severity changed."; }
                case "note" -> { incidents.addNote(id, by, text(b, "text")); message = "Note added."; }
                case "note-edit" -> { incidents.editNote(id, text(b, "noteId"), text(b, "text"), by); message = "Note saved."; }
                case "note-delete" -> { incidents.deleteNote(id, text(b, "noteId")); message = "Note deleted."; }
                case "log" -> { incidents.addLogText(id, text(b, "name"), text(b, "text"), by, text(b, "source").isEmpty() ? "uploaded" : text(b, "source")); message = "Log added and analyzed."; }
                case "log-link" -> { incidents.addLogUrl(id, text(b, "url"), by); message = "Log fetched and analyzed."; }
                case "log-remove" -> { incidents.removeLog(id, text(b, "file")); message = "Log removed."; }
                case "fix" -> {
                    List<String> targets = new java.util.ArrayList<>();
                    if (b.get("targets") instanceof JsonArray ta) for (JsonElement t : ta) if (t.isJsonPrimitive() && targets.size() < 40) targets.add(t.getAsString());
                    incidents.addFix(id, text(b, "text"), b.has("tellPlayers") && b.get("tellPlayers").isJsonPrimitive() && b.get("tellPlayers").getAsBoolean(), targets, by);
                    message = "Fix recorded. It will show on matching incidents.";
                }
                case "fix-worked" -> { incidents.confirmFix(id, text(b, "fixId"), by); message = "Counted: this fix worked here too. Incident set to resolved."; }
                case "log-reanalyze" -> { incidents.reanalyzeLog(id, text(b, "file")); message = "Analysis re-run with the current rules."; }
                default -> throw new Refused("unknown action");
            }
        } finally {
            if (big) bigSlot.release();
        }
        if (what.startsWith("log") || what.startsWith("fix")) host.analysisChanged();
        host.incidentChanged(id);   // the Discord post may need an edit
        JsonObject o = msg(message);
        o.add("detail", incidents.detail(id));
        json(ex, 200, o);
    }

    /**
     * The companion mod's crash upload. Its own token (X-Upload-Token, tokens.json, uploadToken) opens ONLY this endpoint; staff
     * tokens do not work here and this token opens nothing else. Wrong tokens count toward the same per-address lockout.
     */
    private void clientUpload(HttpExchange ex, boolean modsOnly) throws IOException {
        if (uploadToken == null) { send(ex, 404, "text/plain", "not found"); return; }
        if (!ex.getRequestMethod().equals("POST")) { send(ex, 405, "text/plain", "method not allowed"); return; }
        String ip = ex.getRemoteAddress().getAddress().getHostAddress();
        long now = System.currentTimeMillis();
        synchronized (this) {
            Long until = lockedUntil.get(ip);
            if (until != null && now < until) { json(ex, 429, msg("too many failed attempts; wait a minute")); return; }
            String t = ex.getRequestHeaders().getFirst("X-Upload-Token");
            if (t == null || !MessageDigest.isEqual(uploadToken, t.getBytes(StandardCharsets.UTF_8))) {
                Deque<Long> q = failures.computeIfAbsent(ip, k -> new ArrayDeque<>());
                q.addLast(now);
                while (!q.isEmpty() && now - q.peekFirst() > 60_000) q.pollFirst();
                if (q.size() >= 5) { lockedUntil.put(ip, now + 60_000); failures.remove(ip); }
                json(ex, 401, msg("wrong upload token"));
                return;
            }
            Deque<Long> u = uploads.computeIfAbsent(modsOnly ? ip + "#mods" : ip, k -> new ArrayDeque<>());
            while (!u.isEmpty() && now - u.peekFirst() > 3_600_000L) u.pollFirst();
            if (u.size() >= (modsOnly ? 30 : uploadMaxPerHour)) { json(ex, 429, msg("upload limit reached for this address; try again later")); return; }
        }
        if (!uploadSlot.tryAcquire()) { json(ex, 429, msg("another upload is being processed; try again in a moment")); return; }
        try {
            JsonObject b = body(ex, modsOnly ? 400_000 : uploadMaxBytes);
            if (b == null) return;
            if (modsOnly) {
                int n = incidents.acceptClientMods(b);
                synchronized (this) { uploads.computeIfAbsent(ip + "#mods", k -> new ArrayDeque<>()).addLast(System.currentTimeMillis()); }
                log.accept("client mod list stored (" + n + " mods)");
                json(ex, 200, msg("Received. Thank you."));
                return;
            }
            IncidentService.UploadResult r = incidents.acceptClientUpload(b);
            synchronized (this) { uploads.computeIfAbsent(ip, k -> new ArrayDeque<>()).addLast(System.currentTimeMillis()); }
            log.accept("client upload stored: " + r.incidentId() + (r.matched() ? " (matched an existing incident)" : " (new incident)") + ", " + r.files() + " file(s)");
            host.clientUploadAccepted(r.incidentId());
            JsonObject o = msg("Received. Thank you.");
            o.addProperty("incident", r.incidentId());
            o.addProperty("matched", r.matched());
            json(ex, 200, o);
        } finally {
            uploadSlot.release();
        }
    }

    /** Deletes a whole incident. Logged with who did it; alerts are recalculated. */
    private void deleteIncident(HttpExchange ex, Auth auth) throws IOException {
        JsonObject b = body(ex, MAX_BODY);
        if (b == null) return;
        String id = text(b, "id");
        if (!IncidentStore.validId(id)) { json(ex, 400, msg("bad incident name")); return; }
        incidents.deleteIncident(id);
        log.accept("incident " + id + " deleted by " + (auth.link() != null ? auth.link().name() : "staff"));
        host.analysisChanged();
        host.incidentDeleted(id);
        json(ex, 200, msg("Incident deleted."));
    }

    /** Edits a fix (Fixes tab only). Logged with who did it. */
    private void editFix(HttpExchange ex, Auth auth) throws IOException {
        JsonObject b = body(ex, MAX_BODY);
        if (b == null) return;
        String fixId = text(b, "fixId");
        if (!fixId.matches("[a-f0-9-]{1,40}")) { json(ex, 400, msg("bad fix id")); return; }
        List<String> keep = new java.util.ArrayList<>();
        if (b.get("targets") instanceof JsonArray ta) for (JsonElement t : ta) if (t.isJsonPrimitive() && keep.size() < 40) keep.add(t.getAsString());
        incidents.editFix(fixId, text(b, "text"), b.has("tellPlayers") && b.get("tellPlayers").isJsonPrimitive() && b.get("tellPlayers").getAsBoolean(), keep);
        host.analysisChanged();
        log.accept("fix " + fixId + " edited by " + (auth.link() != null ? auth.link().name() : "staff"));
        JsonObject o = incidents.fixesJson();
        o.addProperty("message", "Fix saved.");
        json(ex, 200, o);
    }

    /** Deletes a fix (Fixes tab only). Logged with who did it. */
    private void removeFix(HttpExchange ex, Auth auth) throws IOException {
        JsonObject b = body(ex, MAX_BODY);
        if (b == null) return;
        String fixId = text(b, "fixId");
        if (!fixId.matches("[a-f0-9-]{1,40}")) { json(ex, 400, msg("bad fix id")); return; }
        incidents.removeFix(fixId);
        host.analysisChanged();
        log.accept("fix " + fixId + " deleted by " + (auth.link() != null ? auth.link().name() : "staff"));
        JsonObject o = incidents.fixesJson();
        o.addProperty("message", "Fix deleted.");
        json(ex, 200, o);
    }

    /** Staff rule changes (rules.json). Logged with who did it. */
    private void ruleChange(HttpExchange ex, Auth auth, String what) throws IOException {
        JsonObject b = body(ex, MAX_TEXT_BODY * 8);
        if (b == null) return;
        String by = auth.link() != null ? auth.link().name() : "staff";
        String id = text(b, "id");
        switch (what) {
            case "test" -> {
                if (!bigSlot.tryAcquire()) { json(ex, 429, msg("Another large request is being processed. Try again in a moment.")); return; }
                try { json(ex, 200, incidents.testRule(b, text(b, "sample"))); } finally { bigSlot.release(); }
                return;
            }
            case "save" -> incidents.saveRule(b);
            case "delete" -> incidents.deleteRule(id);
            case "disable" -> incidents.disableRule(id, b.has("disabled") && b.get("disabled").getAsBoolean());
            default -> throw new Refused("unknown action");
        }
        log.accept("rules.json changed by " + by + ": " + what + " " + id.replaceAll("[^A-Za-z0-9._-]", "?"));
        JsonObject o = incidents.rulesJson();
        o.addProperty("message", what.equals("save") ? "Rule saved. It applies to the next analysis." : (what.equals("delete") ? "Rule removed." : "Rule setting changed."));
        json(ex, 200, o);
    }

    /** Dismiss or restore one suspect. The server looks the row up itself, so only the key (kind, dimension, chunk) is taken from the client. */
    private void suspectChange(HttpExchange ex, Auth auth, boolean dismiss) throws IOException {
        JsonObject b = body(ex, MAX_BODY);
        if (b == null) return;
        String kind = text(b, "kind"), dim = text(b, "dim");
        int cx, cz;
        try { cx = b.get("cx").getAsInt(); cz = b.get("cz").getAsInt(); }
        catch (RuntimeException e) { json(ex, 400, msg("bad chunk")); return; }
        if (!dim.matches("[a-z0-9_.-]+:[a-z0-9_./-]+") || dim.length() > 100) { json(ex, 400, msg("bad dimension")); return; }
        String by = auth.link() != null ? auth.link().name() : "staff";
        if (dismiss) host.dismissSuspect(kind, dim, cx, cz, by); else host.restoreSuspect(kind, dim, cx, cz);
        JsonObject o = msg(dismiss ? "Suspect dismissed." : "Suspect restored.");
        o.add("dismissed", host.dismissedSuspects());
        json(ex, 200, o);
    }

    // ---------------------------------------------------------------- helpers

    /** Reads and parses a JSON object body of at most max bytes; on failure answers the request and returns null. */
    private JsonObject body(HttpExchange ex, int max) throws IOException {
        try {
            byte[] body = readBody(ex, max);
            if (body == null) { json(ex, 413, msg(max > MAX_BODY ? "That is too large. Cut the log to its last few megabytes and try again." : "request too large")); return null; }
            return JsonParser.parseString(new String(body, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (RuntimeException e) {
            json(ex, 400, msg("bad JSON"));
            return null;
        }
    }

    private static String text(JsonObject o, String k) {
        JsonElement e = o.get(k);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : "";
    }

    private static byte[] readBody(HttpExchange ex, int max) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            byte[] b = in.readNBytes(max + 1);
            return b.length > max ? null : b;
        }
    }

    private static JsonObject msg(String m) {
        JsonObject o = new JsonObject();
        o.addProperty("message", m);
        return o;
    }

    private static void json(HttpExchange ex, int code, JsonElement body) throws IOException {
        send(ex, code, "application/json; charset=utf-8", new GsonBuilder().disableHtmlEscaping().create().toJson(body).getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange ex, int code, String type, String body) throws IOException {
        send(ex, code, type, body.getBytes(StandardCharsets.UTF_8));
    }

    private static void send(HttpExchange ex, int code, String type, byte[] body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", type);
        ex.sendResponseHeaders(code, body.length == 0 ? -1 : body.length);
        if (body.length > 0) ex.getResponseBody().write(body);
    }
}
