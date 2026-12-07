package com.fjornlabs.crashforensics.panel;

import com.fjornlabs.crashforensics.core.*;
import com.fjornlabs.crashforensics.incident.IncidentRating;
import com.fjornlabs.crashforensics.incident.IncidentService;
import com.fjornlabs.crashforensics.incident.IncidentStore;
import com.fjornlabs.crashforensics.incident.Refused;
import com.google.gson.*;
import com.sun.net.httpserver.*;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Semaphore;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Staff panel on com.sun.net.httpserver (HTTPS if a keystore is configured).
 * <p>
 * Three ways to authenticate, both with a token in a custom header (so a web page cannot forge a request):
 * - PERSONAL link token (LinkStore): tied to one player; teleports run as that player.
 * - SHARED token (tokens.json): the same for everyone; it can do what staff do in the panel (credited "staff", and only if
 * panelAdvanced.sharedTokenActions is on) but never teleport.
 * - ADMIN token (tokens.json adminToken): admin rights (settings, access, staff actions), credited "admin token"; never teleports.
 * Meant to be reachable from outside (port forwarding), so: wrong tokens lock out the sender's address for a minute
 * (per address, never global), Host and Origin are checked, static pages carry a strict CSP, bodies are capped,
 * and nothing here touches game state.
 * Plain HTTP exposes tokens to anyone on the network path; configure a keystore for HTTPS.
 */
public final class PanelServer {
    public record Config(String bind, int port, List<String> allowedHosts, String publicUrl,
                         boolean sharedTokenActions, Path tlsKeystore, String tlsPassword,
                         boolean uploadEnabled, int uploadMaxPerHour, int uploadMaxKb) {
        /**
         * Without the companion upload endpoint.
         */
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
    private final Semaphore bigSlot = new Semaphore(1); // one large upload at a time (memory)
    private final boolean sharedActions;
    private volatile byte[] adminToken;   // tokens.json adminToken: admin rights, no personal link
    private final byte[] token;
    private final Set<String> allowedHosts = new HashSet<>();
    private final Map<String, byte[]> statics = new HashMap<>();
    // per remote address; memory only, never logged
    private final Map<String, Deque<Long>> failures = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Deque<Long>> e) {
            return size() > MAX_TRACKED_ADDRESSES;
        }
    };
    private final Map<String, Long> lockedUntil = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> e) {
            return size() > MAX_TRACKED_ADDRESSES;
        }
    };
    private final Consumer<String> log;
    private byte[] uploadToken;                       // null = companion uploads are off
    private int uploadMaxPerHour = 6, uploadMaxBytes = 4096 * 1024;
    private final Semaphore uploadSlot = new Semaphore(1);
    private final Map<String, Deque<Long>> uploads = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Deque<Long>> e) {
            return size() > MAX_TRACKED_ADDRESSES;
        }
    };

    private PanelServer(HttpServer http, boolean tls, PanelHost host, LinkStore links, IncidentService incidents, String token, Config c, Consumer<String> log) {
        this.http = http;
        this.incidents = incidents;
        this.tls = tls;
        this.host = host;
        this.links = links;
        this.sharedActions = c.sharedTokenActions();
        this.token = token.getBytes(StandardCharsets.UTF_8);
        this.log = log;
        allowedHosts.addAll(List.of("localhost"));
        for (String h : c.allowedHosts()) allowedHosts.add(h.toLowerCase(Locale.ROOT));
        if (c.publicUrl() != null && !c.publicUrl().isBlank()) {
            try {
                String h = URI.create(c.publicUrl()).getHost();
                if (h != null) allowedHosts.add(h.toLowerCase(Locale.ROOT));
            } catch (RuntimeException ignored) {
            }
        }
        for (String f : List.of("index.html", "style.css")) {
            byte[] b = resource(f, log);
            if (b != null) statics.put(f, b);
        }
        statics.put("app.js", appJs(log));
    }

    /**
     * The panel's script, kept in one file per tab under crashforensics-panel/js/ and served as one app.js. The parts
     * share one scope (the wrapper below), so they can use each other's functions; order matters only for the code that
     * runs at load (shell last).
     */
    private static final List<String> APP_PARTS = List.of("core", "incident", "data", "overview", "stats", "fixes",
            "settings", "bugs", "digest", "mods", "connections", "alerts", "incidents", "rules", "audit", "player", "insights", "search", "notify", "shell");

    private static byte[] appJs(Consumer<String> log) {
        StringBuilder b = new StringBuilder("'use strict';\n// All server data is inserted with textContent / createTextNode only, never innerHTML.\n(function () {\n");
        for (String part : APP_PARTS) {
            byte[] p = resource("js/" + part + ".js", log);
            if (p != null) b.append("// ---- ").append(part).append(".js\n").append(new String(p, StandardCharsets.UTF_8)).append('\n');
        }
        return b.append("})();\n").toString().getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] resource(String name, Consumer<String> log) {
        try (InputStream in = PanelServer.class.getResourceAsStream("/crashforensics-panel/" + name)) {
            if (in != null) return in.readAllBytes();
            log.accept("panel file missing from the jar: " + name);
        } catch (IOException e) {
            log.accept("could not read panel file " + name);
        }
        return null;
    }

    /**
     * @throws IOException if the port is taken or the keystore is unusable (the caller logs it and carries on)
     */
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
        s.adminToken = tokens.admin().getBytes(StandardCharsets.UTF_8);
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

    public void stop() {
        http.stop(0);
    }

    public int port() {
        return http.getAddress().getPort();
    }

    public boolean tls() {
        return tls;
    }

    // ---------------------------------------------------------------- request handling

    private void handle(HttpExchange ex) throws IOException {
        try {
            addSecurityHeaders(ex.getResponseHeaders());
            if (!hostAllowed(ex)) {
                send(ex, 403, "text/plain", "forbidden host");
                return;
            }
            String path = ex.getRequestURI().getPath();
            String method = ex.getRequestMethod();
            if (!path.startsWith("/api/")) {
                if (!method.equals("GET")) {
                    send(ex, 405, "text/plain", "method not allowed");
                    return;
                }
                String f = path.equals("/") ? "index.html" : path.substring(1);
                byte[] b = statics.get(f);
                if (b == null) {
                    send(ex, 404, "text/plain", "not found");
                    return;
                }
                send(ex, 200, f.endsWith(".js") ? "text/javascript; charset=utf-8" : f.endsWith(".css") ? "text/css; charset=utf-8" : "text/html; charset=utf-8", b);
                return;
            }
            if (path.equals("/api/client-upload")) {
                clientUpload(ex, false);
                return;
            }
            if (path.equals("/api/client-mods")) {
                clientUpload(ex, true);
                return;
            }
            if (path.equals("/api/client-report")) {
                clientUpload(ex, false, true);
                return;
            }
            if (path.equals("/api/client-asked-log")) {
                clientUpload(ex, false, false, true);
                return;
            }
            if (method.equals("POST") && !originOk(ex)) {
                send(ex, 403, "text/plain", "bad origin");
                return;
            }
            Auth auth = authenticate(ex);
            if (auth.status() == 429) {
                send(ex, 429, "text/plain", "too many failed attempts from your address; wait a minute");
                return;
            }
            if (auth.status() != 200) {
                send(ex, 401, "text/plain", "token required");
                return;
            }
            // a personal link works only while its owner is staff in game (LuckPerms node or op level, checked every 30 s)
            if (auth.link() != null && !path.equals("/api/logout") && "none".equals(host.linkRole(auth.link().id()))) {
                json(ex, 403, msg("Your staff rights in game were removed, so this personal link no longer works."));
                return;
            }
            // signed in by cookie: changes only from the panel's own page (browsers always send Origin with these)
            if (auth.viaCookie() && method.equals("POST") && ex.getRequestHeaders().getFirst("Origin") == null) {
                send(ex, 403, "text/plain", "bad origin");
                return;
            }
            if (!auth.viaCookie() && path.equals("/api/state")) {
                String t = ex.getRequestHeaders().getFirst("X-Panel-Token");
                if (t != null && t.length() <= 200 && t.matches("[A-Za-z0-9_\\-.~]+"))
                    rememberLogin(ex, t, auth.link());
            }
            switch (path) {
                case "/api/state":
                    if (need(ex, "GET")) json(ex, 200, state(auth));
                    break;
                case "/api/incident":
                    if (need(ex, "GET")) incident(ex);
                    break;
                case "/api/stats":
                    if (need(ex, "GET")) json(ex, 200, stats());
                    break;
                case "/api/mods":
                    if (need(ex, "GET")) json(ex, 200, host.modsJson());
                    break;
                case "/api/digest/send":
                    if (need(ex, "POST") && mayAct(ex, auth)) {
                        JsonObject b = body(ex, MAX_BODY);
                        if (b != null)
                            json(ex, 200, msg(host.sendDigest(b.has("days") && b.get("days").getAsInt() == 1 ? 1 : 7, actor(auth))));
                    }
                    break;
                case "/api/history/delete":
                    if (need(ex, "POST") && mayAct(ex, auth)) {
                        JsonObject b = body(ex, MAX_BODY);
                        if (b == null) break;
                        String kind = text(b, "kind");
                        long at;
                        try {
                            at = b.get("atMs").getAsLong();
                        } catch (RuntimeException e) {
                            json(ex, 400, msg("bad time"));
                            break;
                        }
                        host.deleteChange(kind, at, actor(auth));
                        JsonObject r = host.modsJson();
                        r.addProperty("message", "Change deleted from the history.");
                        json(ex, 200, r);
                    }
                    break;
                case "/api/digest":
                    if (need(ex, "GET")) {
                        String q = ex.getRequestURI().getRawQuery();
                        json(ex, 200, host.digest("days=1".equals(q) ? 1 : 7));
                    }
                    break;
                case "/api/tp":
                    if (need(ex, "POST") && mayAct(ex, auth)) tp(ex, auth.link());
                    break;
                case "/api/suspect/dismiss":
                    if (need(ex, "POST") && mayAct(ex, auth)) suspectChange(ex, auth, true);
                    break;
                case "/api/suspect/restore":
                    if (need(ex, "POST") && mayAct(ex, auth)) suspectChange(ex, auth, false);
                    break;
                case "/api/analyze":
                    if (need(ex, "POST") && mayAct(ex, auth)) analyze(ex);
                    break;
                case "/api/ticket":
                    if (need(ex, "POST") && mayHelp(ex, auth)) change(ex, auth, MAX_BODY, "ticket");
                    break;
                case "/api/ticket/remove":
                    if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "ticket-remove");
                    break;
                case "/api/ticket/unlink":
                    if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "ticket-unlink");
                    break;
                case "/api/status":
                    if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "status");
                    break;
                case "/api/severity":
                    if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "severity");
                    break;
                case "/api/rules/save":
                    if (need(ex, "POST") && mayAct(ex, auth)) ruleChange(ex, auth, "save");
                    break;
                case "/api/rules/delete":
                    if (need(ex, "POST") && mayAct(ex, auth)) ruleChange(ex, auth, "delete");
                    break;
                case "/api/rules/disable":
                    if (need(ex, "POST") && mayAct(ex, auth)) ruleChange(ex, auth, "disable");
                    break;
                case "/api/rules/test":
                    if (need(ex, "POST") && mayAct(ex, auth)) ruleChange(ex, auth, "test");
                    break;
                case "/api/rules":
                    if (need(ex, "GET")) json(ex, 200, incidents.rulesJson());
                    break;
                case "/api/access":
                    if (need(ex, "GET")) {
                        if (!isAdmin(auth)) {
                            json(ex, 403, msg("Only admins can see panel access."));
                            break;
                        }
                        json(ex, 200, host.access());
                    }
                    break;
                case "/api/access/role":
                    if (need(ex, "POST") && mayAct(ex, auth)) {
                        if (!isAdmin(auth)) {
                            json(ex, 403, msg("Only admins can change roles."));
                            break;
                        }
                        JsonObject b = body(ex, MAX_BODY);
                        if (b == null) break;
                        String m = host.setRole(text(b, "who"), text(b, "role"), auth.link() != null ? auth.link().id() : null, actor(auth));
                        JsonObject o = host.access();
                        o.addProperty("message", m);
                        json(ex, 200, o);
                    }
                    break;
                case "/api/access/revoke":
                    if (need(ex, "POST") && mayAct(ex, auth)) {
                        if (!isAdmin(auth)) {
                            json(ex, 403, msg("Only admins can end other people's links."));
                            break;
                        }
                        JsonObject b = body(ex, MAX_BODY);
                        if (b == null) break;
                        UUID target;
                        try {
                            target = UUID.fromString(text(b, "id"));
                        } catch (IllegalArgumentException e) {
                            json(ex, 400, msg("bad id"));
                            break;
                        }
                        host.revokeLink(target, actor(auth));
                        JsonObject r = host.access();
                        r.addProperty("message", "Link ended. That person has to run /forensics panel in game again.");
                        json(ex, 200, r);
                    }
                    break;
                case "/api/settings":
                    if (need(ex, "GET") && adminOnly(ex, auth)) json(ex, 200, host.settings());
                    break;
                case "/api/settings/save":
                    if (need(ex, "POST") && mayAct(ex, auth) && adminOnly(ex, auth)) {
                        JsonObject b = body(ex, MAX_TEXT_BODY);
                        if (b != null)
                            json(ex, 200, host.saveSettings(b.get("edits") instanceof JsonObject e ? e : null, actor(auth)));
                    }
                    break;
                case "/api/settings/discord":
                    if (need(ex, "POST") && mayAct(ex, auth) && adminOnly(ex, auth)) {
                        JsonObject b = body(ex, MAX_TEXT_BODY);
                        if (b != null)
                            json(ex, 200, host.saveDiscordSettings(b.get("edits") instanceof JsonObject e ? e : new JsonObject(), actor(auth)));
                    }
                    break;
                case "/api/settings/discord/test":
                    if (need(ex, "POST") && mayAct(ex, auth) && adminOnly(ex, auth)) {
                        if (!bigSlot.tryAcquire()) {
                            json(ex, 429, msg("Another large request is being processed. Try again in a moment."));
                            break;
                        }
                        try {
                            json(ex, 200, host.discordTest());
                        } finally {
                            bigSlot.release();
                        }
                    }
                    break;
                case "/api/mods/curseforge-key":
                    if (need(ex, "POST") && mayAct(ex, auth)) {
                        if (!isAdmin(auth)) {
                            json(ex, 403, msg("Only admins can set the CurseForge API key."));
                            break;
                        }
                        JsonObject b = body(ex, MAX_BODY);
                        if (b != null) json(ex, 200, msg(host.setCurseForgeKey(text(b, "key"), actor(auth))));
                    }
                    break;
                case "/api/mods/pack-side":
                    if (need(ex, "POST") && mayAct(ex, auth)) {
                        JsonObject b = body(ex, MAX_BODY);
                        if (b != null) {
                            long pid = b.has("projectId") && b.get("projectId").isJsonPrimitive() ? b.get("projectId").getAsLong() : -1;
                            json(ex, 200, msg(host.setPackSide(pid, text(b, "side"), actor(auth))));
                        }
                    }
                    break;
                case "/api/incident/ask-log":
                    if (need(ex, "POST") && mayHelp(ex, auth)) {
                        JsonObject b = body(ex, MAX_BODY);
                        if (b != null) {
                            String by = actor(auth);
                            String id = text(b, "id");
                            if (!IncidentStore.validId(id)) json(ex, 400, msg("bad incident name"));
                            else {
                                String m = host.askForLog(id, by);
                                AuditLog.note(by, "panel", "ask-log", IncidentCode.of(id), "");
                                JsonObject o = msg(m);
                                o.add("detail", incidents.detail(id));
                                json(ex, 200, o);
                            }
                        }
                    }
                    break;
                case "/api/incidents/bulk":
                    if (need(ex, "POST") && mayAct(ex, auth)) bulk(ex, auth);
                    break;
                case "/api/maintenance":
                    if (need(ex, "POST") && mayAct(ex, auth)) {
                        JsonObject b = body(ex, MAX_BODY);
                        if (b != null) {
                            String by = actor(auth);
                            int min = b.has("minutes") && b.get("minutes").isJsonPrimitive() ? b.get("minutes").getAsInt() : 0;
                            String m = host.maintenance(Math.max(0, Math.min(1440, min)), by);
                            AuditLog.note(by, "panel", "maintenance", "", min > 0 ? min + " min" : "ended");
                            json(ex, 200, msg(m));
                        }
                    }
                    break;
                case "/api/insights":
                    if (need(ex, "GET")) json(ex, 200, host.insights());
                    break;
                case "/api/player/delete":
                    if (need(ex, "POST") && mayAct(ex, auth)) {
                        if (!isAdmin(auth)) {
                            json(ex, 403, msg("Only admins can delete a player's data."));
                            break;
                        }
                        JsonObject b = body(ex, MAX_BODY);
                        if (b != null) {
                            String m = host.deletePlayer(text(b, "name"), actor(auth));
                            host.analysisChanged();
                            json(ex, 200, msg(m));
                        }
                    }
                    break;
                case "/api/player":
                    if (need(ex, "GET")) json(ex, 200, host.player(query(ex).getOrDefault("name", "")));
                    break;
                case "/api/audit":
                    if (need(ex, "GET")) {
                        if (!isAdmin(auth)) {
                            json(ex, 403, msg("Only admins can see the staff actions."));
                            break;
                        }
                        AuditLog a = AuditLog.current();
                        Map<String, String> qp = query(ex);
                        int limit = 300;
                        try {
                            limit = Math.max(1, Math.min(1000, Integer.parseInt(qp.getOrDefault("limit", "300"))));
                        } catch (NumberFormatException ignored) {
                        }
                        json(ex, 200, a == null ? new JsonObject() : a.json(limit, qp.getOrDefault("q", "")));
                    }
                    break;
                case "/api/mods/compare-pack":
                    if (need(ex, "POST") && mayAct(ex, auth))
                        json(ex, 200, msg(host.compareClientPack(actor(auth))));
                    break;
                case "/api/connection/dismiss":
                    if (need(ex, "POST") && mayAct(ex, auth)) {
                        JsonObject b = body(ex, MAX_BODY);
                        if (b != null) {
                            host.dismissConnection(text(b, "id"), actor(auth));
                            json(ex, 200, msg("Dismissed. The list updates in a moment."));
                        }
                    }
                    break;
                case "/api/logwatch":
                    if (need(ex, "GET")) json(ex, 200, host.logWatch());
                    break;
                case "/api/logwatch/change":
                    if (need(ex, "POST") && mayAct(ex, auth)) {
                        JsonObject b = body(ex, MAX_BODY);
                        if (b == null) break;
                        host.logWatchChange(text(b, "key"), text(b, "action"), actor(auth));
                        JsonObject r = host.logWatch();
                        r.addProperty("message", "Done.");
                        json(ex, 200, r);
                    }
                    break;
                case "/api/spark/run":
                    if (need(ex, "POST") && mayAct(ex, auth)) {
                        JsonObject b = body(ex, MAX_BODY);
                        if (b != null)
                            json(ex, 200, msg(host.sparkRun(text(b, "what"), actor(auth))));
                    }
                    break;
                case "/api/settings/discord/report-button":
                    if (need(ex, "POST") && mayAct(ex, auth) && adminOnly(ex, auth)) {
                        if (!bigSlot.tryAcquire()) {
                            json(ex, 429, msg("Another large request is being processed. Try again in a moment."));
                            break;
                        }
                        try {
                            json(ex, 200, msg(host.postReportButton(actor(auth))));
                        } finally {
                            bigSlot.release();
                        }
                    }
                    break;
                case "/api/ignored":
                    if (need(ex, "GET")) json(ex, 200, host.ignoredReasons());
                    break;
                case "/api/ignored/test":
                    if (need(ex, "GET")) {
                        String q = ex.getRequestURI().getRawQuery(), text = "";
                        if (q != null && q.startsWith("text="))
                            text = URLDecoder.decode(q.substring(5), StandardCharsets.UTF_8);
                        json(ex, 200, host.testIgnored(text.length() > 500 ? text.substring(0, 500) : text));
                    }
                    break;
                case "/api/ignored/change":
                    if (need(ex, "POST") && mayAct(ex, auth)) {
                        JsonObject b = body(ex, MAX_BODY);
                        if (b != null)
                            json(ex, 200, host.changeIgnoredReasons(text(b, "action"), b.has("pattern") && b.get("pattern").isJsonPrimitive() ? b.get("pattern").getAsString() : "", actor(auth)));
                    }
                    break;
                case "/api/share/export":
                    if (need(ex, "GET")) json(ex, 200, incidents.exportShare());
                    break;
                case "/api/share/import":
                    if (need(ex, "POST") && mayAct(ex, auth)) shareImport(ex, auth);
                    break;
                case "/api/modrules":
                    if (need(ex, "GET")) json(ex, 200, host.modRules());
                    break;
                case "/api/modrules/save":
                    if (need(ex, "POST") && mayAct(ex, auth)) modRuleChange(ex, auth, true);
                    break;
                case "/api/modrules/delete":
                    if (need(ex, "POST") && mayAct(ex, auth)) modRuleChange(ex, auth, false);
                    break;
                case "/api/rules/unmatched":
                    if (need(ex, "GET")) json(ex, 200, incidents.unmatchedJson(host.incidents()));
                    break;
                case "/api/note":
                    if (need(ex, "POST") && mayHelp(ex, auth)) change(ex, auth, MAX_TEXT_BODY, "note");
                    break;
                case "/api/note/edit":
                    if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_TEXT_BODY, "note-edit");
                    break;
                case "/api/note/delete":
                    if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "note-delete");
                    break;
                case "/api/log/download":
                    if (need(ex, "GET")) logDownload(ex);
                    break;
                case "/api/incident/bugreport":
                    if (need(ex, "GET")) bugReport(ex);
                    break;
                case "/api/search":
                    if (need(ex, "GET")) search(ex);
                    break;
                case "/api/archive":
                    if (need(ex, "GET")) json(ex, 200, incidents.archiveJson());
                    break;
                case "/api/archive/download":
                    if (need(ex, "GET")) archiveDownload(ex);
                    break;
                case "/api/watch":
                    if (need(ex, "GET"))
                        json(ex, 200, incidents.watchWords() == null ? new JsonObject() : incidents.watchWords().json());
                    break;
                case "/api/watch/add":
                    if (need(ex, "POST") && mayAct(ex, auth)) watchChange(ex, auth, true);
                    break;
                case "/api/watch/remove":
                    if (need(ex, "POST") && mayAct(ex, auth)) watchChange(ex, auth, false);
                    break;
                case "/api/watch/hit":
                    if (need(ex, "POST") && mayAct(ex, auth)) watchHit(ex, auth);
                    break;
                case "/api/incident/image":
                    if (need(ex, "GET")) {
                        String q = ex.getRequestURI().getRawQuery(), sid = "", name = "";
                        if (q != null) for (String part : q.split("&")) {
                            if (part.startsWith("id="))
                                sid = URLDecoder.decode(part.substring(3), StandardCharsets.UTF_8);
                            else if (part.startsWith("name="))
                                name = URLDecoder.decode(part.substring(5), StandardCharsets.UTF_8);
                        }
                        if (!IncidentStore.validId(sid)) {
                            json(ex, 400, msg("bad incident name"));
                            break;
                        }
                        byte[] img = incidents.image(sid, name);
                        if (img == null) {
                            json(ex, 404, msg("no such picture"));
                            break;
                        }
                        JsonObject o = new JsonObject();
                        o.addProperty("type", name.endsWith(".jpg") ? "image/jpeg" : "image/png");
                        o.addProperty("data", Base64.getEncoder().encodeToString(img));
                        json(ex, 200, o);
                    }
                    break;
                case "/api/incident/timeline":
                    if (need(ex, "GET")) timeline(ex);
                    break;
                case "/api/log":
                    if (need(ex, "POST") && mayHelp(ex, auth)) change(ex, auth, MAX_BIG_BODY, "log");
                    break;
                case "/api/log/link":
                    if (need(ex, "POST") && mayHelp(ex, auth)) change(ex, auth, MAX_BODY, "log-link");
                    break;
                case "/api/log/remove":
                    if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "log-remove");
                    break;
                case "/api/fix":
                    if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "fix");
                    break;
                case "/api/incident/delete":
                    if (need(ex, "POST") && mayAct(ex, auth)) deleteIncident(ex, auth);
                    break;
                case "/api/fix/worked":
                    if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "fix-worked");
                    break;
                case "/api/fixes":
                    if (need(ex, "GET")) json(ex, 200, incidents.fixesJson());
                    break;
                case "/api/fixes/remove":
                    if (need(ex, "POST") && mayAct(ex, auth)) removeFix(ex, auth);
                    break;
                case "/api/fixes/edit":
                    if (need(ex, "POST") && mayAct(ex, auth)) editFix(ex, auth);
                    break;
                case "/api/log/reanalyze":
                    if (need(ex, "POST") && mayAct(ex, auth)) change(ex, auth, MAX_BODY, "log-reanalyze");
                    break;
                case "/api/logout":
                    if (need(ex, "POST")) {
                        if (auth.link() != null) links.revoke(auth.link().id());
                        forgetLogin(ex);
                        json(ex, 200, msg("Signed out."));
                    }
                    break;
                default:
                    send(ex, 404, "text/plain", "not found");
            }
        } catch (Refused r) {
            try {
                json(ex, 400, msg(r.getMessage()));
            } catch (IOException | RuntimeException ignored) {
            }
        } catch (RuntimeException e) {
            log.accept("panel request failed: " + e.getClass().getSimpleName());
            try {
                send(ex, 500, "text/plain", "internal error");
            } catch (RuntimeException ignored) {
            }
        } finally {
            ex.close();
        }
    }

    private boolean need(HttpExchange ex, String method) throws IOException {
        if (ex.getRequestMethod().equals(method)) return true;
        send(ex, 405, "text/plain", "method not allowed");
        return false;
    }

    /**
     * Accepts localhost, any IP address, the public host and configured names; rejects other names (DNS-rebinding pages).
     */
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

    /**
     * viaCookie: signed in by the remembered-login cookie (not the token header).
     */
    /** link: a personal link, or null for a token; admin: signed in with the admin token. */
    private record Auth(int status, LinkStore.Link link, boolean viaCookie, boolean adminToken) {
        Auth(int status, LinkStore.Link link) {
            this(status, link, false, false);
        }

        Auth(int status, LinkStore.Link link, boolean viaCookie) {
            this(status, link, viaCookie, false);
        }
    }

    /** Who to credit a change to: the personal link's name, "admin token", or "staff" for the shared token. */
    private static String actor(Auth auth) {
        return auth.link() != null ? auth.link().name() : auth.adminToken() ? "admin token" : "staff";
    }

    private static final String COOKIE = "cf_panel";

    private static String cookieToken(HttpExchange ex) {
        List<String> all = ex.getRequestHeaders().get("Cookie");
        if (all == null) return null;
        for (String h : all)
            for (String part : h.split(";")) {
                String p = part.strip();
                if (p.startsWith(COOKIE + "=")) {
                    String v = p.substring(COOKIE.length() + 1);
                    return v.isEmpty() || v.length() > 200 ? null : v;
                }
            }
        return null;
    }

    /**
     * Remembers the login in an HttpOnly, SameSite=Strict cookie (Secure on HTTPS), so links from Discord open signed in.
     */
    private void rememberLogin(HttpExchange ex, String t, LinkStore.Link link) {
        long maxAge = link != null && link.expiresMs() > 0 ? Math.max(60, (link.expiresMs() - System.currentTimeMillis()) / 1000) : 30L * 86_400;
        boolean https = ex instanceof com.sun.net.httpserver.HttpsExchange;
        ex.getResponseHeaders().add("Set-Cookie", COOKIE + "=" + t + "; Path=/; Max-Age=" + maxAge + "; HttpOnly; SameSite=Strict" + (https ? "; Secure" : ""));
    }

    private static void forgetLogin(HttpExchange ex) {
        ex.getResponseHeaders().add("Set-Cookie", COOKIE + "=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict");
    }

    /**
     * 200 ok (link is null for the shared token), 401 missing/wrong, 429 this address is locked.
     */
    private synchronized Auth authenticate(HttpExchange ex) {
        long now = System.currentTimeMillis();
        String ip = ex.getRemoteAddress().getAddress().getHostAddress();
        Long until = lockedUntil.get(ip);
        if (until != null && now < until) return new Auth(429, null);
        String t = ex.getRequestHeaders().getFirst("X-Panel-Token");
        if (t == null || t.isEmpty()) {
            // no header: the remembered login, if any (a stale cookie is not a failed attempt; it is just cleared)
            String c = cookieToken(ex);
            if (c == null) return new Auth(401, null);
            if (MessageDigest.isEqual(token, c.getBytes(StandardCharsets.UTF_8))) return new Auth(200, null, true);
            if (adminToken != null && MessageDigest.isEqual(adminToken, c.getBytes(StandardCharsets.UTF_8))) return new Auth(200, null, true, true);
            LinkStore.Link l = links.lookup(c);
            if (l != null) return new Auth(200, l, true);
            forgetLogin(ex);
            return new Auth(401, null);
        }
        if (MessageDigest.isEqual(token, t.getBytes(StandardCharsets.UTF_8))) return new Auth(200, null);
        if (adminToken != null && MessageDigest.isEqual(adminToken, t.getBytes(StandardCharsets.UTF_8))) return new Auth(200, null, false, true);
        if (t != null) {
            LinkStore.Link l = links.lookup(t);
            if (l != null) return new Auth(200, l);
            // a wrong token counts against this address only; a missing one is just the page loading
            Deque<Long> q = failures.computeIfAbsent(ip, k -> new ArrayDeque<>());
            q.addLast(now);
            while (!q.isEmpty() && now - q.peekFirst() > 60_000) q.pollFirst();
            if (q.size() >= 5) {
                lockedUntil.put(ip, now + 60_000);
                failures.remove(ip);
                return new Auth(429, null);
            }
        }
        return new Auth(401, null);
    }

    /**
     * Admin: the admin token, or a personal link whose owner has the admin node or op level in game. The shared token is never admin.
     */
    private boolean isAdmin(Auth auth) {
        if (auth.adminToken()) return true;
        return auth.link() != null && "admin".equals(host.linkRole(auth.link().id()));
    }

    /** Settings are for admins only (detection rules are not settings: staff edit those). Answers 403 otherwise. */
    private boolean adminOnly(HttpExchange ex, Auth auth) throws IOException {
        if (isAdmin(auth)) return true;
        json(ex, 403, msg("Only admins can see and change the settings."));
        return false;
    }

    /**
     * Actions need actions enabled and, for the shared token, the shared-token setting. There is no per-minute limit.
     */
    private boolean mayAct(HttpExchange ex, Auth auth) throws IOException {
        if (!mayHelp(ex, auth)) return false;
        if (auth.link() != null && "helper".equals(host.linkRole(auth.link().id()))) {
            json(ex, 403, msg("Helpers can look, add notes and logs and ask players for logs. Ask staff for this."));
            return false;
        }
        return true;
    }

    /**
     * What helpers may do as well: add notes, logs and ticket links, and ask players for their logs.
     */
    private boolean mayHelp(HttpExchange ex, Auth auth) throws IOException {
        if (!host.actionsEnabled()) {
            json(ex, 403, msg("Actions are disabled in config (panelActionsEnabled)."));
            return false;
        }
        if (auth.link() == null && !auth.adminToken() && !sharedActions) {
            json(ex, 403, msg("Actions with the shared token are off. Use your personal link: /forensics panel in game."));
            return false;
        }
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

    /**
     * Charts and the health grade. Reads snapshots only.
     */
    private JsonObject stats() {
        long now = System.currentTimeMillis();
        List<ServerStats.Sample> samples = host.statsSamples();
        JsonArray rows = new JsonArray();
        for (var s : samples) {
            JsonArray a = new JsonArray();
            a.add(s.t());
            a.add(Math.round(s.tps() * 10) / 10.0);
            a.add(Math.round(s.mspt() * 10) / 10.0);
            a.add(s.players());
            a.add(s.heapUsedMb());
            a.add(s.heapMaxMb());
            rows.add(a);
        }
        int inc24 = 0;
        for (IncidentView v : host.incidents())
            if (now - v.timeMs() <= 24 * 3_600_000L && !"report".equals(v.category())) inc24++;
        int high = 0, crit = 0;
        String sj = host.suspectsJson();
        try {
            if (sj != null && !sj.isBlank()) {
                IncidentRating rc = new IncidentRating(JsonParser.parseString(sj), List.of(), incidents::analysisRank);
                for (String k : new String[]{"chunkPeaks", "repeatSpots"}) {
                    if (!(rc.suspects() instanceof JsonObject so) || !(so.get(k) instanceof JsonArray arr)) continue;
                    for (JsonElement e : arr)
                        if (e instanceof JsonObject p && p.has("sev")) {
                            String s = p.get("sev").getAsString();
                            if (s.equals("critical")) crit++;
                            else if (s.equals("high")) high++;
                        }
                }
            }
        } catch (RuntimeException ignored) {
        }
        var h = HealthGrade.compute(samples, now, inc24, high, crit);
        JsonObject o = new JsonObject();
        o.add("samples", rows);
        JsonObject g = new JsonObject();
        g.addProperty("grade", h.grade());
        g.addProperty("score", h.score());
        g.addProperty("label", h.label());
        g.addProperty("advice", h.advice());
        JsonArray rs = new JsonArray();
        h.reasons().forEach(rs::add);
        g.add("reasons", rs);
        o.add("health", g);
        return o;
    }

    private JsonObject state(Auth auth) {
        JsonObject o = new JsonObject();
        JsonObject me = new JsonObject();
        boolean personal = auth.link() != null;
        me.addProperty("role", personal ? host.linkRole(auth.link().id()) : auth.adminToken() ? "admin" : "shared");
        boolean help = host.actionsEnabled() && (personal || auth.adminToken() || sharedActions);
        boolean helperOnly = personal && "helper".equals(host.linkRole(auth.link().id()));
        me.addProperty("canHelp", help);
        o.add("maintenance", host.maintenanceJson());                // notes, logs, ticket links, asking for logs
        me.addProperty("canAct", help && !helperOnly);   // everything else
        me.addProperty("canTeleport", personal && host.actionsEnabled());
        me.addProperty("encrypted", tls);
        if (auth.adminToken()) {
            me.addProperty("name", "Admin token");
            me.addProperty("adminToken", true);
        }
        if (personal) {
            me.addProperty("name", auth.link().name());
            if (auth.link().expiresMs() > 0)
                me.addProperty("expiresInMs", Math.max(0, auth.link().expiresMs() - System.currentTimeMillis()));
        }
        o.add("me", me);
        PanelHost.Live live = host.live();
        o.addProperty("now", System.currentTimeMillis());
        JsonObject l = new JsonObject();
        if (live != null) {
            l.addProperty("msptAvg", Math.round(live.msptAvg() * 10) / 10.0);
            if (live.timeMs() > 0) l.addProperty("ageMs", System.currentTimeMillis() - live.timeMs());   // 0: no sample yet (just started)
            JsonArray names = new JsonArray();
            for (PanelHost.Who w : live.players()) names.add(w.name());
            l.add("players", names);
            if (live.memMaxMb() > 0) {
                l.addProperty("memUsedMb", live.memUsedMb());
                l.addProperty("memMaxMb", live.memMaxMb());
            }
            if (live.startedMs() > 0) l.addProperty("startedMs", live.startedMs());
        }
        o.add("live", l);
        JsonObject mc = host.lastModChange();
        if (mc != null) o.add("lastModChange", mc);
        JsonObject si = host.serverInfo();
        if (si != null) o.add("serverInfo", si);
        o.addProperty("status", host.statusLine());
        String sj = host.suspectsJson();
        JsonElement sus = null;
        try {
            if (sj != null && !sj.isBlank()) sus = JsonParser.parseString(sj);
        } catch (RuntimeException ignored) {
        }
        IncidentRating rc = new IncidentRating(sus, host.incidents(), incidents::analysisRank);
        o.add("suspects", sus);
        o.add("dismissed", host.dismissedSuspects());
        JsonArray inc = new JsonArray();
        List<IncidentView> views = host.incidents();
        for (int i = views.size() - 1; i >= Math.max(0, views.size() - MAX_INCIDENT_ROWS); i--) {
            IncidentView v = views.get(i);
            JsonObject r = new JsonObject();
            r.addProperty("id", v.id());
            r.addProperty("code", IncidentCode.of(v.id()));
            if ("report".equals(v.category())) r.addProperty("reason", incidents.reportText(v.id()));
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
            if (v.lastDim() != null) {
                r.addProperty("lastDim", v.lastDim());
                r.addProperty("lastCx", v.lastCx());
                r.addProperty("lastCz", v.lastCz());
            }
            inc.add(r);
        }
        o.add("incidents", inc);
        return o;
    }

    /**
     * Raw text of one attached log. Read-only, so any signed-in login may fetch it. Sent as plain text, never rendered by the browser.
     */
    private void logDownload(HttpExchange ex) throws IOException {
        String q = ex.getRequestURI().getRawQuery();
        String id = null, file = null;
        if (q != null) for (String part : q.split("&")) {
            if (part.startsWith("id=")) id = URLDecoder.decode(part.substring(3), StandardCharsets.UTF_8);
            else if (part.startsWith("file=")) file = URLDecoder.decode(part.substring(5), StandardCharsets.UTF_8);
        }
        if (!IncidentStore.validId(id)) {
            json(ex, 400, msg("bad incident name"));
            return;
        }
        String text = incidents.logText(id, file);
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        send(ex, 200, "text/plain; charset=utf-8", text);
    }

    /**
     * Dismiss, restore or delete one watch word match: {word, incident, action}.
     */
    private void watchHit(HttpExchange ex, Auth auth) throws IOException {
        JsonObject b = body(ex, MAX_BODY);
        if (b == null) return;
        var w = incidents.watchWords();
        if (w == null) {
            json(ex, 400, msg("Watch words are not available."));
            return;
        }
        String incident = text(b, "incident"), action = text(b, "action");
        if (!IncidentStore.validId(incident)) {
            json(ex, 400, msg("bad incident name"));
            return;
        }
        w.changeHit(text(b, "word"), incident, action);
        if (action.equals("delete"))
            log.accept("watch word match deleted by " + (actor(auth)));
        AuditLog.note(actor(auth), "panel", "watch-hit-delete", "", "");
        JsonObject o = w.json();
        o.addProperty("message", switch (action) {
            case "dismiss" -> "Match dismissed.";
            case "restore" -> "Match restored.";
            default -> "Match deleted.";
        });
        json(ex, 200, o);
    }

    /**
     * Share import: {pack, apply, replace}. Without apply it only reports what would change. Logged with who did it.
     */
    private void shareImport(HttpExchange ex, Auth auth) throws IOException {
        if (!bigSlot.tryAcquire()) {
            json(ex, 429, msg("Another large request is being processed. Try again in a moment."));
            return;
        }
        try {
            JsonObject b = body(ex, 5 * 1024 * 1024);
            if (b == null) return;
            if (!(b.get("pack") instanceof JsonObject pack)) {
                json(ex, 400, msg("No share file in the request."));
                return;
            }
            boolean apply = b.has("apply") && b.get("apply").getAsBoolean(), replace = b.has("replace") && b.get("replace").getAsBoolean();
            JsonObject r = incidents.importShare(pack, apply, replace);
            if (apply) {
                log.accept("share file imported by " + (actor(auth)) + ": " + r.get("toAdd").getAsInt() + " added, " + r.get("toChange").getAsInt() + " changed");
                AuditLog.note(actor(auth), "panel", "share-import", "", r.get("toAdd").getAsInt() + " added, " + r.get("toChange").getAsInt() + " changed");
                host.analysisChanged();
            }
            json(ex, 200, r);
        } finally {
            bigSlot.release();
        }
    }

    /**
     * Add or remove a watch word. Logged with who did it.
     */
    private void watchChange(HttpExchange ex, Auth auth, boolean add) throws IOException {
        JsonObject b = body(ex, MAX_BODY);
        if (b == null) return;
        var w = incidents.watchWords();
        if (w == null) {
            json(ex, 400, msg("Watch words are not available."));
            return;
        }
        String by = actor(auth), word = text(b, "word");
        if (add) w.add(word, by, System.currentTimeMillis());
        else w.remove(word);
        log.accept("watch word " + (add ? "added" : "removed") + " by " + by);
        AuditLog.note(by, "panel", add ? "watch-word-add" : "watch-word-remove", "", "");
        JsonObject o = w.json();
        o.addProperty("message", add ? "Watching for it in new logs." : "Watch word removed.");
        json(ex, 200, o);
    }

    /**
     * One archived incident as a zip: ?id=...
     */
    private void archiveDownload(HttpExchange ex) throws IOException {
        String q = ex.getRequestURI().getRawQuery(), id = null;
        if (q != null) for (String part : q.split("&"))
            if (part.startsWith("id=")) id = URLDecoder.decode(part.substring(3), StandardCharsets.UTF_8);
        if (!IncidentStore.validId(id)) {
            json(ex, 400, msg("bad incident name"));
            return;
        }
        byte[] z = incidents.archiveZip(id);
        if (z == null) {
            json(ex, 404, msg("That incident is not in the archive."));
            return;
        }
        ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"" + id + ".zip\"");
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        send(ex, 200, "application/zip", z);
    }

    /**
     * The combined timeline of one incident: ?id=...
     */
    private void timeline(HttpExchange ex) throws IOException {
        String q = ex.getRequestURI().getRawQuery(), id = null;
        if (q != null) for (String part : q.split("&"))
            if (part.startsWith("id=")) id = URLDecoder.decode(part.substring(3), StandardCharsets.UTF_8);
        if (!IncidentStore.validId(id)) {
            json(ex, 400, msg("bad incident name"));
            return;
        }
        json(ex, 200, incidents.timelineJson(id));
    }

    /**
     * Search inside attached logs: ?q=text (plain text, 3-100 characters). One search at a time.
     */
    private void search(HttpExchange ex) throws IOException {
        String q = ex.getRequestURI().getRawQuery(), text = "";
        if (q != null) for (String part : q.split("&"))
            if (part.startsWith("q=")) text = URLDecoder.decode(part.substring(2), StandardCharsets.UTF_8);
        if (!bigSlot.tryAcquire()) {
            json(ex, 429, msg("Another large request is being processed. Try again in a moment."));
            return;
        }
        try {
            json(ex, 200, incidents.searchLogs(host.incidents(), text));
        } finally {
            bigSlot.release();
        }
    }

    /**
     * Bug report for a mod author: ?id=...&format=md (text) or zip. Read-only, personal details removed.
     */
    private void bugReport(HttpExchange ex) throws IOException {
        String q = ex.getRequestURI().getRawQuery();
        String id = null, format = "md";
        if (q != null) for (String part : q.split("&")) {
            if (part.startsWith("id=")) id = URLDecoder.decode(part.substring(3), StandardCharsets.UTF_8);
            else if (part.startsWith("format=")) format = part.substring(7);
        }
        if (!IncidentStore.validId(id)) {
            json(ex, 400, msg("bad incident name"));
            return;
        }
        ex.getResponseHeaders().set("X-Content-Type-Options", "nosniff");
        if (format.equals("zip")) {
            ex.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"bug-report-" + id + ".zip\"");
            send(ex, 200, "application/zip", incidents.bugReportZip(id));
        } else send(ex, 200, "text/plain; charset=utf-8", incidents.bugReportMarkdown(id));
    }

    private void incident(HttpExchange ex) throws IOException {
        String q = ex.getRequestURI().getRawQuery();
        String id = null;
        if (q != null) for (String part : q.split("&"))
            if (part.startsWith("id=")) id = URLDecoder.decode(part.substring(3), StandardCharsets.UTF_8);
        if (!IncidentStore.validId(id)) {
            json(ex, 400, msg("bad incident name"));
            return;
        }
        JsonObject d = incidents.detail(id);
        for (IncidentView v : host.incidents()) {
            if (!v.id().equals(id)) continue;
            SeverityRater.Rating r = new IncidentRating(suspectsOf(host.suspectsJson()), host.incidents(), incidents::analysisRank).rate(v);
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
        try {
            return sj != null && !sj.isBlank() ? JsonParser.parseString(sj) : null;
        } catch (RuntimeException e) {
            return null;
        }
    }


    private void tp(HttpExchange ex, LinkStore.Link link) throws IOException {
        if (link == null) {
            json(ex, 403, msg("Teleports need your personal link: run /forensics panel in game."));
            return;
        }
        JsonObject b = body(ex, MAX_BODY);
        if (b == null) return;
        String dim = text(b, "dim");
        if (!DIM.matcher(dim).matches()) {
            json(ex, 400, msg("bad dimension"));
            return;
        }
        int cx, cz;
        try {
            cx = b.get("cx").getAsInt();
            cz = b.get("cz").getAsInt();
        } catch (RuntimeException e) {
            json(ex, 400, msg("cx and cz must be whole numbers"));
            return;
        }
        if (Math.abs(cx) > MAX_CHUNK || Math.abs(cz) > MAX_CHUNK) {
            json(ex, 400, msg("chunk out of range"));
            return;
        }
        json(ex, 200, msg(host.requestTeleport(link.id(), dim, cx * 16 + 8, cz * 16 + 8)));
    }

    /**
     * Standalone analysis: pasted text, a link, or the server's own latest.log / newest crash report. Nothing is stored.
     */
    private void analyze(HttpExchange ex) throws IOException {
        JsonObject b = body(ex, MAX_BIG_BODY);
        if (b == null) return;
        if (!bigSlot.tryAcquire()) {
            json(ex, 429, msg("Another large request is being processed. Try again in a moment."));
            return;
        }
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

    /**
     * Every change to one incident (notes, ticket links, attached logs). Credited to the personal link's name, or "staff" for the shared token.
     */
    private void change(HttpExchange ex, Auth auth, int maxBody, String what) throws IOException {
        JsonObject b = body(ex, maxBody);
        if (b == null) return;
        String id = text(b, "id");
        if (!IncidentStore.validId(id)) {
            json(ex, 400, msg("bad incident name"));
            return;
        }
        String by = actor(auth);
        String message;
        boolean big = what.equals("log");
        if (big && !bigSlot.tryAcquire()) {
            json(ex, 429, msg("Another large request is being processed. Try again in a moment."));
            return;
        }
        try {
            switch (what) {
                case "ticket" -> {
                    incidents.addLink(id, text(b, "url"), by);
                    message = "Link added.";
                }
                case "ticket-remove" -> {
                    incidents.removeLink(id, text(b, "url"));
                    message = "Link removed.";
                }
                case "ticket-unlink" -> {
                    String ch = text(b, "channel");
                    if (!ch.matches("\\d{15,21}")) throw new Refused("bad channel");
                    incidents.unlinkTicket(id, ch);
                    message = "Ticket unlinked. Its messages are no longer collected here.";
                }
                case "status" -> {
                    incidents.setStatus(id, text(b, "status"), by);
                    message = "Status changed.";
                }
                case "severity" -> {
                    incidents.setSeverity(id, text(b, "severity"), by);
                    message = "Severity changed.";
                }
                case "note" -> {
                    incidents.addNote(id, by, text(b, "text"));
                    message = "Note added.";
                }
                case "note-edit" -> {
                    incidents.editNote(id, text(b, "noteId"), text(b, "text"), by);
                    message = "Note saved.";
                }
                case "note-delete" -> {
                    incidents.deleteNote(id, text(b, "noteId"));
                    message = "Note deleted.";
                }
                case "log" -> {
                    incidents.addLogText(id, text(b, "name"), text(b, "text"), by, text(b, "source").isEmpty() ? "uploaded" : text(b, "source"));
                    message = "Log added and analyzed.";
                }
                case "log-link" -> {
                    incidents.addLogUrl(id, text(b, "url"), by);
                    message = "Log fetched and analyzed.";
                }
                case "log-remove" -> {
                    incidents.removeLog(id, text(b, "file"));
                    message = "Log removed.";
                }
                case "fix" -> {
                    List<String> targets = new ArrayList<>();
                    if (b.get("targets") instanceof JsonArray ta) for (JsonElement t : ta)
                        if (t.isJsonPrimitive() && targets.size() < 40) targets.add(t.getAsString());
                    incidents.addFix(id, text(b, "text"), b.has("tellPlayers") && b.get("tellPlayers").isJsonPrimitive() && b.get("tellPlayers").getAsBoolean(), targets, by);
                    message = "Fix recorded. It will show on matching incidents.";
                }
                case "fix-worked" -> {
                    incidents.confirmFix(id, text(b, "fixId"), by);
                    message = "Counted: this fix worked here too. Incident set to resolved.";
                }
                case "log-reanalyze" -> {
                    incidents.reanalyzeLog(id, text(b, "file"));
                    message = "Analysis re-run with the current rules.";
                }
                default -> throw new Refused("unknown action");
            }
        } finally {
            if (big) bigSlot.release();
        }
        if (!what.equals("log-reanalyze")) AuditLog.note(by, "panel", what, IncidentCode.of(id), auditDetail(what, b));
        if (what.startsWith("log") || what.startsWith("fix")) host.analysisChanged();
        host.incidentChanged(id);   // the Discord post may need an edit
        JsonObject o = msg(message);
        o.add("detail", incidents.detail(id));
        json(ex, 200, o);
    }

    /** The query string as name -> value (decoded; the first value of a name wins; at most 20 names). */
    private static Map<String, String> query(HttpExchange ex) {
        Map<String, String> out = new HashMap<>();
        String q = ex.getRequestURI().getRawQuery();
        if (q == null) return out;
        for (String part : q.split("&")) {
            if (out.size() >= 20) break;
            int eq = part.indexOf('=');
            String k = eq < 0 ? part : part.substring(0, eq), v = eq < 0 ? "" : part.substring(eq + 1);
            try {
                out.putIfAbsent(URLDecoder.decode(k, StandardCharsets.UTF_8), URLDecoder.decode(v, StandardCharsets.UTF_8));
            } catch (IllegalArgumentException ignored) {
            }
        }
        return out;
    }

    /** The interesting value of a change for the staff action log ("resolved", the fix text, the log's name...). */
    private static String auditDetail(String what, JsonObject b) {
        return switch (what) {
            case "status" -> text(b, "status");
            case "severity" -> text(b, "severity");
            case "fix" -> text(b, "text");
            case "fix-worked" -> "fix " + text(b, "fixId");
            case "log" -> text(b, "name");
            case "log-link", "ticket", "ticket-remove" -> text(b, "url");
            default -> "";
        };
    }

    /**
     * The companion mod's crash upload. Its own token (X-Upload-Token, tokens.json, uploadToken) opens ONLY this endpoint; staff
     * tokens do not work here and this token opens nothing else. Wrong tokens count toward the same per-address lockout.
     */
    private void clientUpload(HttpExchange ex, boolean modsOnly) throws IOException {
        clientUpload(ex, modsOnly, false);
    }

    /**
     * report: a bug report from the in-game window (text + its log, session and pictures); same token and limits.
     */
    private void clientUpload(HttpExchange ex, boolean modsOnly, boolean report) throws IOException {
        clientUpload(ex, modsOnly, report, false);
    }

    /**
     * asked: a log a player's game sends because staff asked for it (with the one-time request code).
     */
    private void clientUpload(HttpExchange ex, boolean modsOnly, boolean report, boolean asked) throws IOException {
        if (uploadToken == null) {
            send(ex, 404, "text/plain", "not found");
            return;
        }
        if (!ex.getRequestMethod().equals("POST")) {
            send(ex, 405, "text/plain", "method not allowed");
            return;
        }
        String ip = ex.getRemoteAddress().getAddress().getHostAddress();
        long now = System.currentTimeMillis();
        synchronized (this) {
            Long until = lockedUntil.get(ip);
            if (until != null && now < until) {
                json(ex, 429, msg("too many failed attempts; wait a minute"));
                return;
            }
            String t = ex.getRequestHeaders().getFirst("X-Upload-Token");
            if (t == null || !MessageDigest.isEqual(uploadToken, t.getBytes(StandardCharsets.UTF_8))) {
                Deque<Long> q = failures.computeIfAbsent(ip, k -> new ArrayDeque<>());
                q.addLast(now);
                while (!q.isEmpty() && now - q.peekFirst() > 60_000) q.pollFirst();
                if (q.size() >= 5) {
                    lockedUntil.put(ip, now + 60_000);
                    failures.remove(ip);
                }
                json(ex, 401, msg("wrong upload token"));
                return;
            }
            Deque<Long> u = uploads.computeIfAbsent(modsOnly ? ip + "#mods" : ip, k -> new ArrayDeque<>());
            while (!u.isEmpty() && now - u.peekFirst() > 3_600_000L) u.pollFirst();
            if (u.size() >= (modsOnly ? 30 : uploadMaxPerHour)) {
                json(ex, 429, msg("upload limit reached for this address; try again later"));
                return;
            }
        }
        if (!uploadSlot.tryAcquire()) {
            json(ex, 429, msg("another upload is being processed; try again in a moment"));
            return;
        }
        try {
            JsonObject b = body(ex, modsOnly ? 400_000 : report ? uploadMaxBytes + IncidentStore.MAX_IMAGES * (IncidentStore.MAX_IMAGE_BYTES * 4 / 3 + 1024) : uploadMaxBytes);
            if (b == null) return;
            if (asked) {
                JsonObject pl = b.get("player") instanceof JsonObject p ? p : new JsonObject();
                String name = text(pl, "name");
                if (!name.matches("[A-Za-z0-9_]{3,16}")) {
                    json(ex, 400, msg("bad player name"));
                    return;
                }
                String id;
                try {
                    id = host.takeAskedLog(text(b, "request"), name);
                } catch (Refused r) {
                    json(ex, 403, msg(r.getMessage()));
                    return;
                }
                // named by when it came, so several asks on one incident stay apart: asked-19-48-latest.log, asked-19-48-actions.txt
                String stamp = java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH-mm"));
                if (b.get("files") instanceof JsonArray fa)
                    for (JsonElement fe : fa)
                        if (fe instanceof JsonObject fo) {
                            String fn = text(fo, "name");
                            fo.addProperty("name", "asked-" + stamp + "-" + (fn.equals("client-actions.txt") ? "actions.txt" : fn.isEmpty() ? "file.txt" : fn));
                        }
                int n = incidents.attachReport(id, name, b);
                synchronized (this) {
                    uploads.computeIfAbsent(ip, k -> new ArrayDeque<>()).addLast(System.currentTimeMillis());
                }
                log.accept("log asked for by staff received from " + name + " for " + id + " (" + n + " file(s))");
                incidents.addNote(id, "CrashForensics", name + " sent the log staff asked for (" + n + " file" + (n == 1 ? "" : "s") + ").");
                host.incidentChanged(id);
                JsonObject o = msg("Thank you, your log was added to " + IncidentCode.of(id) + ".");
                o.addProperty("code", IncidentCode.of(id));
                json(ex, 200, o);
                return;
            }
            if (report) {
                JsonObject pl = b.get("player") instanceof JsonObject p ? p : new JsonObject();
                String name = text(pl, "name"), uuid = text(pl, "uuid");
                if (!name.matches("[A-Za-z0-9_]{3,16}")) {
                    json(ex, 400, msg("bad player name"));
                    return;
                }
                String id = host.playerReport(name, uuid, text(b, "text"));
                // the report exists from here on: answer with its ID even when its files cannot be added
                int n = 0;
                String filesProblem = null;
                try {
                    n = incidents.attachReport(id, name, b);
                } catch (RuntimeException e) {
                    filesProblem = e instanceof Refused ? e.getMessage() : e.getClass().getSimpleName();
                }
                synchronized (this) {
                    uploads.computeIfAbsent(ip, k -> new ArrayDeque<>()).addLast(System.currentTimeMillis());
                }
                log.accept("bug report from " + name + " stored: " + id + ", " + n + " attachment(s)" + (filesProblem == null ? "" : "; files not added: " + filesProblem));
                host.clientUploadAccepted(id);
                JsonObject o = msg(filesProblem == null ? "Report received. Thank you." : "Report received, but its files could not be added (" + filesProblem + ").");
                o.addProperty("incident", id);
                o.addProperty("code", IncidentCode.of(id));
                json(ex, 200, o);
                return;
            }
            if (modsOnly) {
                int n = incidents.acceptClientMods(b);
                synchronized (this) {
                    uploads.computeIfAbsent(ip + "#mods", k -> new ArrayDeque<>()).addLast(System.currentTimeMillis());
                }
                log.accept("client mod list stored (" + n + " mods)");
                json(ex, 200, msg("Received. Thank you."));
                return;
            }
            IncidentService.UploadResult r = incidents.acceptClientUpload(b);
            synchronized (this) {
                uploads.computeIfAbsent(ip, k -> new ArrayDeque<>()).addLast(System.currentTimeMillis());
            }
            if (r.incidentId() == null) {   // a disconnect log with no incident to go with: nothing stored, nothing to retry
                log.accept("client disconnect log not stored: no incident of that player or of the server at that time");
                JsonObject o = msg("Nothing to attach it to; not stored.");
                o.addProperty("matched", false);
                json(ex, 200, o);
                return;
            }
            log.accept("client upload stored: " + r.incidentId() + (r.matched() ? " (matched an existing incident)" : " (new incident)") + ", " + r.files() + " file(s)");
            host.clientUploadAccepted(r.incidentId());
            JsonObject o = msg("Received. Thank you.");
            o.addProperty("incident", r.incidentId());
            o.addProperty("code", IncidentCode.of(r.incidentId()));
            o.addProperty("matched", r.matched());
            json(ex, 200, o);
        } finally {
            uploadSlot.release();
        }
    }

    /**
     * Deletes a whole incident. Logged with who did it; alerts are recalculated.
     */
    private void deleteIncident(HttpExchange ex, Auth auth) throws IOException {
        JsonObject b = body(ex, MAX_BODY);
        if (b == null) return;
        String id = text(b, "id");
        if (!IncidentStore.validId(id)) {
            json(ex, 400, msg("bad incident name"));
            return;
        }
        boolean report = "report".equals(incidents.category(id));
        incidents.deleteIncident(id);
        log.accept((report ? "bug report " : "incident ") + id + " deleted by " + (actor(auth)));
        AuditLog.note(actor(auth), "panel", report ? "report-delete" : "incident-delete", IncidentCode.of(id), id);
        host.analysisChanged();
        host.incidentDeleted(id);
        json(ex, 200, msg(report ? "Bug report deleted." : "Incident deleted."));
    }

    /**
     * Several incidents at once (the Incidents list's tick boxes): {ids: [...], action: "status" | "delete", status?}.
     * Each one is changed like on its own page (staff action log, Discord update). At most 200.
     */
    private void bulk(HttpExchange ex, Auth auth) throws IOException {
        JsonObject b = body(ex, 64_000);
        if (b == null) return;
        String by = actor(auth);
        String action = text(b, "action"), status = text(b, "status");
        if (!(b.get("ids") instanceof JsonArray ids) || ids.isEmpty() || ids.size() > 200) {
            json(ex, 400, msg("1 to 200 incidents expected"));
            return;
        }
        if (!action.equals("delete") && !(action.equals("status") && IncidentStore.STATUSES.contains(status))) {
            json(ex, 400, msg("bad action"));
            return;
        }
        int done = 0, failed = 0;
        for (JsonElement e : ids) {
            String id = e.isJsonPrimitive() ? e.getAsString() : "";
            if (!IncidentStore.validId(id)) {
                failed++;
                continue;
            }
            try {
                if (action.equals("delete")) {
                    boolean report = "report".equals(incidents.category(id));
                    incidents.deleteIncident(id);
                    AuditLog.note(by, "panel", report ? "report-delete" : "incident-delete", IncidentCode.of(id), id + " (bulk)");
                    host.incidentDeleted(id);
                } else {
                    incidents.setStatus(id, status, by);
                    AuditLog.note(by, "panel", "status", IncidentCode.of(id), status + " (bulk)");
                    host.incidentChanged(id);
                }
                done++;
            } catch (RuntimeException err) {
                failed++;
            }
        }
        host.analysisChanged();
        log.accept("bulk " + (action.equals("delete") ? "delete" : "status " + status) + " of " + done + " incident(s) by " + by);
        json(ex, 200, msg((action.equals("delete") ? "Deleted " : "Changed ") + done + (done == 1 ? " incident" : " incidents") + (failed > 0 ? "; " + failed + " could not be changed." : ".")));
    }

    /**
     * Edits a fix (Fixes tab only). Logged with who did it.
     */
    private void editFix(HttpExchange ex, Auth auth) throws IOException {
        JsonObject b = body(ex, MAX_BODY);
        if (b == null) return;
        String fixId = text(b, "fixId");
        if (!fixId.matches("[a-f0-9-]{1,40}")) {
            json(ex, 400, msg("bad fix id"));
            return;
        }
        List<String> keep = new ArrayList<>();
        if (b.get("targets") instanceof JsonArray ta)
            for (JsonElement t : ta) if (t.isJsonPrimitive() && keep.size() < 40) keep.add(t.getAsString());
        incidents.editFix(fixId, text(b, "text"), b.has("tellPlayers") && b.get("tellPlayers").isJsonPrimitive() && b.get("tellPlayers").getAsBoolean(), keep);
        host.analysisChanged();
        log.accept("fix " + fixId + " edited by " + (actor(auth)));
        AuditLog.note(actor(auth), "panel", "fix-edit", "fix " + fixId, text(b, "text"));
        JsonObject o = incidents.fixesJson();
        o.addProperty("message", "Fix saved.");
        json(ex, 200, o);
    }

    /**
     * Deletes a fix (Fixes tab only). Logged with who did it.
     */
    private void removeFix(HttpExchange ex, Auth auth) throws IOException {
        JsonObject b = body(ex, MAX_BODY);
        if (b == null) return;
        String fixId = text(b, "fixId");
        if (!fixId.matches("[a-f0-9-]{1,40}")) {
            json(ex, 400, msg("bad fix id"));
            return;
        }
        incidents.removeFix(fixId);
        host.analysisChanged();
        log.accept("fix " + fixId + " deleted by " + (actor(auth)));
        AuditLog.note(actor(auth), "panel", "fix-delete", "fix " + fixId, "");
        JsonObject o = incidents.fixesJson();
        o.addProperty("message", "Fix deleted.");
        json(ex, 200, o);
    }

    /**
     * Mod rule changes (mod-rules.json) from the Rules tab. Logged with who did it.
     */
    private void modRuleChange(HttpExchange ex, Auth auth, boolean save) throws IOException {
        JsonObject b = body(ex, MAX_BODY);
        if (b == null) return;
        String by = actor(auth);
        String id = save ? host.saveModRule(b) : text(b, "id");
        if (!save) host.deleteModRule(id);
        log.accept("mod-rules.json changed by " + by + ": " + (save ? "save " : "delete ") + id.replaceAll("[^A-Za-z0-9._-]", "?"));
        AuditLog.note(by, "panel", save ? "mod-rule-save" : "mod-rule-delete", id, "");
        JsonObject o = host.modRules();
        o.addProperty("message", save ? "Mod rule saved. It applies right away." : "Mod rule deleted.");
        json(ex, 200, o);
    }

    /**
     * Staff rule changes (rules.json). Logged with who did it.
     */
    private void ruleChange(HttpExchange ex, Auth auth, String what) throws IOException {
        JsonObject b = body(ex, MAX_TEXT_BODY * 8);
        if (b == null) return;
        String by = actor(auth);
        String id = text(b, "id");
        switch (what) {
            case "test" -> {
                if (!bigSlot.tryAcquire()) {
                    json(ex, 429, msg("Another large request is being processed. Try again in a moment."));
                    return;
                }
                try {
                    json(ex, 200, incidents.testRule(b, text(b, "sample")));
                } finally {
                    bigSlot.release();
                }
                return;
            }
            case "save" -> incidents.saveRule(b);
            case "delete" -> incidents.deleteRule(id);
            case "disable" -> incidents.disableRule(id, b.has("disabled") && b.get("disabled").getAsBoolean());
            default -> throw new Refused("unknown action");
        }
        log.accept("rules.json changed by " + by + ": " + what + " " + id.replaceAll("[^A-Za-z0-9._-]", "?"));
        AuditLog.note(by, "panel", "rule-" + what, id, "");
        JsonObject o = incidents.rulesJson();
        o.addProperty("message", what.equals("save") ? "Rule saved. It applies to the next analysis." : (what.equals("delete") ? "Rule removed." : "Rule setting changed."));
        json(ex, 200, o);
    }

    /**
     * Dismiss or restore one suspect. The server looks the row up itself, so only the key (kind, dimension, chunk) is taken from the client.
     */
    private void suspectChange(HttpExchange ex, Auth auth, boolean dismiss) throws IOException {
        JsonObject b = body(ex, MAX_BODY);
        if (b == null) return;
        String kind = text(b, "kind"), dim = text(b, "dim");
        int cx, cz;
        try {
            cx = b.get("cx").getAsInt();
            cz = b.get("cz").getAsInt();
        } catch (RuntimeException e) {
            json(ex, 400, msg("bad chunk"));
            return;
        }
        if (!dim.matches("[a-z0-9_.-]+:[a-z0-9_./-]+") || dim.length() > 100) {
            json(ex, 400, msg("bad dimension"));
            return;
        }
        String by = actor(auth);
        boolean delete = dismiss && b.has("delete") && b.get("delete").isJsonPrimitive() && b.get("delete").getAsBoolean();
        if (dismiss) host.dismissSuspect(kind, dim, cx, cz, by, delete);
        else host.restoreSuspect(kind, dim, cx, cz);
        JsonObject o = msg(delete ? "Alert deleted." : dismiss ? "Alert dismissed. It comes back if it gets worse." : "Alert restored.");
        o.add("dismissed", host.dismissedSuspects());
        json(ex, 200, o);
    }

    // ---------------------------------------------------------------- helpers

    /**
     * Reads and parses a JSON object body of at most max bytes; on failure answers the request and returns null.
     */
    private JsonObject body(HttpExchange ex, int max) throws IOException {
        try {
            byte[] body = readBody(ex, max);
            if (body == null) {
                json(ex, 413, msg(max > MAX_BODY ? "That is too large. Cut the log to its last few megabytes and try again." : "request too large"));
                return null;
            }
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
