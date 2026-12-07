package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.SuspectsRunner;
import com.google.gson.*;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;

/**
 * CurseForge's official API (api.curseforge.com) for mods that are not on Modrinth. It needs an API key, which every server
 * owner gets for free at console.curseforge.com (CurseForge's terms do not allow shipping one in a public mod); it is kept
 * in crash-forensics/curseforge.json and never shown again or logged. Jars are found by their CurseForge fingerprint
 * (MurmurHash2 of the jar without whitespace bytes); only fingerprints and CurseForge ids are sent. Bounded: 300 jars, 10 s
 * timeouts, 4 MB answers, 25 changelogs per check.
 */
public final class CurseForge {
    private static final String API = "https://api.curseforge.com/v1";
    static final int MINECRAFT = 432;
    private static final int NEOFORGE = 6, MAX_JARS = 300, MAX_ANSWER = 4 * 1024 * 1024, MAX_CHANGELOGS = 25;

    private final Path file;
    private volatile String key = "";

    public CurseForge(Path file) {
        this.file = file;
        try {
            SuspectsRunner.ownerOnly(file);   // holds the API key
            if (Files.isRegularFile(file) && Files.size(file) < 10_000) {
                JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
                if (o.has("apiKey")) key = clean(o.get("apiKey").getAsString());
            }
        } catch (IOException | RuntimeException ignored) {
        }
    }

    public boolean hasKey() {
        return !key.isEmpty();
    }

    /**
     * For the panel: which key is stored, without showing it ("60 characters, ends with …abc"); "" when none.
     */
    public String keyHint() {
        String k = key;
        return k.isEmpty() ? "" : k.length() + " characters, ends with \u2026" + k.substring(Math.max(0, k.length() - 3));
    }

    public String key() {
        return key;
    }

    /**
     * Stores (or with "" removes) the key. Refused when it does not look like a CurseForge key.
     */
    public synchronized void setKey(String k) throws IOException {
        String c = clean(k == null ? "" : k);
        if (!c.isEmpty()) {
            String low = c.toLowerCase(Locale.ROOT);
            if (low.contains("curseforge") || low.startsWith("http") || low.startsWith("www.") || low.matches("[a-z0-9.-]+\\.(com|net|org|io)(/.*)?"))
                throw new IllegalArgumentException("That is a web address, not the key. Open console.curseforge.com, go to API keys, and copy the key itself (about 60 characters, usually starting with $2a$10$).");
            if (!c.matches("[A-Za-z0-9$./_+=-]{40,120}"))
                throw new IllegalArgumentException("That does not look like a CurseForge API key (they are about 60 characters, usually starting with $2a$10$). Copy it again from console.curseforge.com (API keys).");
        }
        JsonObject o = new JsonObject();
        o.addProperty("_about", "CurseForge API key for the mod update check and changelog links (from console.curseforge.com). Secret: never share this file.");
        o.addProperty("apiKey", c);
        SuspectsRunner.writePrivate(file, o + "\n");
        key = c;
    }

    private static String clean(String s) {
        return s.strip().replaceAll("\\s", "");
    }

    // ------------------------------------------------------------------ fingerprint

    /**
     * CurseForge's file fingerprint: MurmurHash2 (seed 1) over the file without the bytes 9, 10, 13 and 32. -1 when unreadable.
     */
    public static long fingerprint(Path jar) {
        try {
            if (jar == null || !Files.isRegularFile(jar) || Files.size(jar) > 256L * 1024 * 1024) return -1;
            return murmur2(normalize(Files.readAllBytes(jar)));
        } catch (IOException | RuntimeException e) {
            return -1;
        }
    }

    static byte[] normalize(byte[] in) {
        byte[] out = new byte[in.length];
        int n = 0;
        for (byte b : in) if (b != 9 && b != 10 && b != 13 && b != 32) out[n++] = b;
        return Arrays.copyOf(out, n);
    }

    static long murmur2(byte[] data) {
        final int m = 0x5bd1e995, r = 24, len = data.length;
        int h = 1 ^ len, i = 0;
        for (; i + 4 <= len; i += 4) {
            int k = (data[i] & 0xff) | (data[i + 1] & 0xff) << 8 | (data[i + 2] & 0xff) << 16 | (data[i + 3] & 0xff) << 24;
            k *= m;
            k ^= k >>> r;
            k *= m;
            h *= m;
            h ^= k;
        }
        switch (len - i) {
            case 3:
                h ^= (data[i + 2] & 0xff) << 16;
            case 2:
                h ^= (data[i + 1] & 0xff) << 8;
            case 1:
                h ^= data[i] & 0xff;
                h *= m;
            default:
                break;
        }
        h ^= h >>> 13;
        h *= m;
        h ^= h >>> 15;
        return h & 0xffffffffL;
    }

    // ------------------------------------------------------------------ lookup

    /**
     * Looks the jars up. For each found jar (by our mod id): {source:"curseforge", project, link (the installed file's
     * page), versionsLink, installedName, installedDate, onCurseForge:true, changelog? (installed file), and when
     * gameVersion is given: update? and beta? ({name, type, date, link, changelog?}) for NeoForge files of that Minecraft
     * version}. Jars CurseForge does not know are left out. Throws IOException when the API cannot be used (no key, refused, down).
     */
    public Map<String, JsonObject> lookup(List<ModChangelogs.Jar> jars, String gameVersion, boolean installedChangelogs) throws IOException, InterruptedException {
        String k = key;
        if (k.isEmpty()) throw new IOException("no CurseForge API key set");
        Map<Long, ModChangelogs.Jar> byPrint = new LinkedHashMap<>();
        for (ModChangelogs.Jar j : jars.subList(0, Math.min(MAX_JARS, jars.size()))) {
            long f = fingerprint(j.file());
            if (f >= 0) byPrint.putIfAbsent(f, j);
        }
        Map<String, JsonObject> out = new HashMap<>();
        if (byPrint.isEmpty()) return out;
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
        JsonObject req = new JsonObject();
        JsonArray prints = new JsonArray();
        byPrint.keySet().forEach(prints::add);
        req.add("fingerprints", prints);
        JsonObject fp = call(http, k, "POST", "/fingerprints/" + MINECRAFT, req).getAsJsonObject();
        JsonArray matches = fp.get("data") instanceof JsonObject d && d.get("exactMatches") instanceof JsonArray a ? a : new JsonArray();
        record Hit(ModChangelogs.Jar jar, long modId, JsonObject file) {
        }
        List<Hit> hits = new ArrayList<>();
        for (JsonElement e : matches) {
            if (!(e instanceof JsonObject mt) || !(mt.get("file") instanceof JsonObject f)) continue;
            long print = f.has("fileFingerprint") ? f.get("fileFingerprint").getAsLong() : -1;
            ModChangelogs.Jar j = byPrint.get(print);
            if (j == null || !mt.has("id")) continue;
            hits.add(new Hit(j, mt.get("id").getAsLong(), f));
        }
        if (hits.isEmpty()) return out;
        // the mods: names, pages and the newest file per Minecraft version and loader
        JsonObject modsReq = new JsonObject();
        JsonArray modIds = new JsonArray();
        hits.forEach(h -> {
            if (!modIds.contains(new JsonPrimitive(h.modId))) modIds.add(h.modId);
        });
        modsReq.add("modIds", modIds);
        Map<Long, JsonObject> mods = new HashMap<>();
        JsonElement mr = call(http, k, "POST", "/mods", modsReq);
        if (mr instanceof JsonObject mo && mo.get("data") instanceof JsonArray md)
            for (JsonElement e : md) if (e instanceof JsonObject m && m.has("id")) mods.put(m.get("id").getAsLong(), m);
        // newer files: pick them from the latest-files index, then fetch their details (dates, names) in one request
        Map<String, long[]> newer = new HashMap<>();   // our mod id -> {release fileId, any fileId}
        JsonArray wanted = new JsonArray();
        if (gameVersion != null) for (Hit h : hits) {
            JsonObject m = mods.get(h.modId);
            if (m == null || !(m.get("latestFilesIndexes") instanceof JsonArray idx)) continue;
            long installed = h.file.get("id").getAsLong(), rel = -1, any = -1;
            for (JsonElement e : idx) {
                if (!(e instanceof JsonObject x) || !gameVersion.equals(ModChangelogs.str(x, "gameVersion"))) continue;
                int loader = x.has("modLoader") && x.get("modLoader").isJsonPrimitive() ? x.get("modLoader").getAsInt() : -1;
                if (loader != NEOFORGE) continue;
                long fid = x.get("fileId").getAsLong();
                if (fid <= installed) continue;   // file ids grow over time
                int type = x.has("releaseType") ? x.get("releaseType").getAsInt() : 1;
                if (type == 1) rel = Math.max(rel, fid);
                any = Math.max(any, fid);
            }
            if (rel > 0 || any > 0) {
                newer.put(h.jar.modId(), new long[]{rel, any});
                if (rel > 0 && !wanted.contains(new JsonPrimitive(rel))) wanted.add(rel);
                if (any > 0 && !wanted.contains(new JsonPrimitive(any))) wanted.add(any);
            }
        }
        Map<Long, JsonObject> files = new HashMap<>();
        if (!wanted.isEmpty()) {
            JsonObject fr = new JsonObject();
            fr.add("fileIds", wanted);
            JsonElement fa = call(http, k, "POST", "/mods/files", fr);
            if (fa instanceof JsonObject fo && fo.get("data") instanceof JsonArray fd) for (JsonElement e : fd)
                if (e instanceof JsonObject f && f.has("id")) files.put(f.get("id").getAsLong(), f);
        }
        int changelogs = 0;
        for (Hit h : hits) {
            JsonObject m = mods.get(h.modId);
            String site = m != null && m.get("links") instanceof JsonObject l ? ModChangelogs.str(l, "websiteUrl") : "";
            if (!site.matches("https://www\\.curseforge\\.com/minecraft/[a-z0-9-]{1,40}/[A-Za-z0-9_.-]{1,100}"))
                site = "";
            JsonObject o = new JsonObject();
            o.addProperty("source", "curseforge");
            o.addProperty("onCurseForge", true);
            if (m != null) o.addProperty("project", ModChangelogs.clip(ModChangelogs.str(m, "name"), 100));
            long installedId = h.file.get("id").getAsLong();
            if (!site.isEmpty()) {
                o.addProperty("link", site + "/files/" + installedId);
                o.addProperty("versionsLink", site + "/files");
            }
            o.addProperty("installedName", ModChangelogs.clip(ModChangelogs.str(h.file, "displayName"), 80));
            o.addProperty("installedDate", ModChangelogs.str(h.file, "fileDate"));
            o.addProperty("versionName", ModChangelogs.clip(ModChangelogs.str(h.file, "displayName"), 80));
            if (installedChangelogs && changelogs < MAX_CHANGELOGS) {
                String cl = changelog(http, k, h.modId, installedId);
                if (!cl.isEmpty()) {
                    o.addProperty("changelog", cl);
                    changelogs++;
                }
            }
            long[] nw = newer.get(h.jar.modId());
            if (nw != null) {
                if (nw[0] > 0 && files.containsKey(nw[0])) {
                    JsonObject u = version(files.get(nw[0]), site);
                    if (changelogs < MAX_CHANGELOGS) {
                        String cl = changelog(http, k, h.modId, nw[0]);
                        if (!cl.isEmpty()) {
                            u.addProperty("changelog", ModChangelogs.clip(cl, 1500));
                            changelogs++;
                        }
                    }
                    o.add("update", u);
                }
                if (nw[1] > 0 && nw[1] != nw[0] && files.containsKey(nw[1])) {
                    JsonObject b = version(files.get(nw[1]), site);
                    if (!"release".equals(ModChangelogs.str(b, "type"))) o.add("beta", b);
                }
            }
            out.put(h.jar.modId(), o);
        }
        return out;
    }

    private static JsonObject version(JsonObject f, String site) {
        JsonObject o = new JsonObject();
        o.addProperty("name", ModChangelogs.clip(ModChangelogs.str(f, "displayName"), 80));
        int t = f.has("releaseType") ? f.get("releaseType").getAsInt() : 1;
        o.addProperty("type", t == 2 ? "beta" : t == 3 ? "alpha" : "release");
        o.addProperty("date", ModChangelogs.str(f, "fileDate"));
        if (!site.isEmpty()) o.addProperty("link", site + "/files/" + f.get("id").getAsLong());
        return o;
    }

    /**
     * A file's changelog as plain text (CurseForge sends HTML), or "".
     */
    private static String changelog(HttpClient http, String k, long modId, long fileId) {
        try {
            JsonElement e = call(http, k, "GET", "/mods/" + modId + "/files/" + fileId + "/changelog", null);
            String html = e instanceof JsonObject o ? ModChangelogs.str(o, "data") : "";
            String text = html.replaceAll("(?i)<br\\s*/?>|</p>|</li>|</h[1-6]>", "\n").replaceAll("<[^>]*>", "")
                    .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'")
                    .replaceAll("\n{3,}", "\n\n").strip();
            return ModChangelogs.clip(text, 3000);
        } catch (IOException | RuntimeException e) {
            return "";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return "";
        }
    }

    static JsonElement call(HttpClient http, String key, String method, String path, JsonObject body) throws IOException, InterruptedException {
        HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(API + path)).timeout(Duration.ofSeconds(10))
                .header("x-api-key", key).header("Accept", "application/json").header("User-Agent", "CrashForensics (Minecraft server mod)");
        if (body != null)
            b.header("Content-Type", "application/json").method(method, HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8));
        else b.method(method, HttpRequest.BodyPublishers.noBody());
        HttpResponse<InputStream> r = http.send(b.build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = r.body()) {
            if (r.statusCode() == 401 || r.statusCode() == 403)
                throw new IOException("CurseForge refused the API key (HTTP " + r.statusCode() + ")");
            if (r.statusCode() != 200) throw new IOException("CurseForge answered HTTP " + r.statusCode());
            byte[] data = in.readNBytes(MAX_ANSWER + 1);
            if (data.length > MAX_ANSWER) throw new IOException("CurseForge's answer was too large");
            return JsonParser.parseString(new String(data, StandardCharsets.UTF_8));
        }
    }
}
