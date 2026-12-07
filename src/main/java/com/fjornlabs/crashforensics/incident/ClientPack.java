package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.SuspectsRunner;
import com.google.gson.*;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * The server's mods next to the client modpack the players download from CurseForge. The pack is set in config.json
 * (general.clientPack: its CurseForge page, or the project id; a link to one file, .../files/123, pins that version,
 * otherwise the newest file is used). Its manifest.json is read from the pack zip (the download stops once it is found;
 * nothing is saved), the server's jars are identified by their CurseForge fingerprint, and both lists are compared by
 * CurseForge project: other versions, mods only in the pack, mods only on the server, and server jars CurseForge does not
 * know. CurseForge's Client/Server tags on a file say which side a mod is meant for, so the usual client-only and
 * server-only mods can be told apart from real gaps. For every mod in the pack, a newer release for the pack's Minecraft
 * version and loader is listed as an update the pack could take. Needs the CurseForge API key. Kept in
 * crash-forensics/client-pack.json.
 */
public final class ClientPack {
    private static final int MODPACKS = 4471, MODS = 6, MAX_PACK_FILES = 1500, MAX_JARS = 400;
    private static final long MAX_DOWNLOAD = 600L * 1024 * 1024;
    private static final int MAX_MANIFEST = 4 * 1024 * 1024;
    /**
     * CurseForge slugs of well-known mods that only run in the game client (rendering, sound, menus, minimaps). Used when
     * CurseForge's tags say nothing; staff can still mark any mod themselves.
     */
    private static final Set<String> KNOWN_CLIENT = Set.of(
            "sodium", "iris", "embeddium", "oculus", "rubidium", "xaeros-minimap", "xaeros-world-map", "mouse-tweaks",
            "controlling", "entityculling", "immediatelyfast", "dynamic-fps", "not-enough-animations", "zoomify",
            "ok-zoomer", "betterf3", "sound-physics-remastered", "ambientsounds", "falling-leaves-forge", "continuity",
            "chat-heads", "catalogue", "configured", "legendary-tooltips", "item-borders", "distant-horizons",
            "fancymenu", "lambdynamiclights", "entity-model-features", "entity-texture-features-fabric",
            "presence-footsteps", "skin-layers-3d", "cull-leaves", "better-advancements", "cherished-worlds",
            "blur-forge", "drippy-loading-screen", "smooth-boot-reloaded", "enhanced-block-entities", "fps-reducer",
            "fullbrightnesstoggle", "jei-tweaks", "reeses-sodium-options", "sodium-extra", "notenoughcrashes");
    private static final Set<String> DOWNLOAD_HOSTS = Set.of("edge.forgecdn.net", "mediafilez.forgecdn.net", "media.forgecdn.net");
    private static final Pattern PAGE = Pattern.compile("^https?://(?:www\\.)?curseforge\\.com/minecraft/modpacks/([a-z0-9-]{1,100})(?:/files/(\\d{1,12}))?/?(?:[?#].*)?$");
    private static final Pattern SITE = Pattern.compile("https://www\\.curseforge\\.com/minecraft/[a-z0-9-]{1,40}/[A-Za-z0-9_.-]{1,100}");

    /** A server mod jar: the mod ids it holds and the file. */
    public record Jar(List<String> modIds, Path file) {
    }

    private final Path file, sidesFile;
    private volatile JsonObject state = new JsonObject();
    /** Staff's own word on a mod, by CurseForge project id: "client", "server" or "both" (its side), or "ignore". */
    private final Map<String, String> sides = new LinkedHashMap<>();

    public ClientPack(Path file) {
        this.file = file;
        this.sidesFile = file.resolveSibling("client-pack-sides.json");
        try {
            if (Files.isRegularFile(sidesFile) && Files.size(sidesFile) < 500_000)
                for (var e : JsonParser.parseString(Files.readString(sidesFile, StandardCharsets.UTF_8)).getAsJsonObject().entrySet())
                    if (e.getKey().matches("\\d{1,12}") && e.getValue().isJsonPrimitive()) sides.put(e.getKey(), e.getValue().getAsString());
        } catch (IOException | RuntimeException ignored) {
        }
        try {
            if (Files.isRegularFile(file) && Files.size(file) < 8_000_000)
                state = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (IOException | RuntimeException ignored) {
        }
    }

    public JsonObject json() {
        JsonObject o = state.deepCopy();
        JsonObject s = new JsonObject();
        synchronized (sides) {
            sides.forEach(s::addProperty);
        }
        o.add("sideOverrides", s);
        return o;
    }

    /**
     * Staff marks a mod as client-only, server-only, needed on both sides, or ignored (an intentional difference); ""
     * forgets the mark. Applies right away.
     */
    public void setSide(long projectId, String side) throws IOException {
        if (projectId <= 0) throw new IllegalArgumentException("bad project");
        String s = side == null ? "" : side.strip();
        if (!s.isEmpty() && !s.equals("client") && !s.equals("server") && !s.equals("both") && !s.equals("ignore"))
            throw new IllegalArgumentException("mark must be client, server, both or ignore");
        JsonObject o = new JsonObject();
        synchronized (sides) {
            if (s.isEmpty()) sides.remove(String.valueOf(projectId));
            else {
                if (sides.size() >= 5000 && !sides.containsKey(String.valueOf(projectId))) throw new IllegalArgumentException("too many marked mods");
                sides.put(String.valueOf(projectId), s);
            }
            sides.forEach(o::addProperty);
        }
        SuspectsRunner.writeAtomic(sidesFile, o + "\n");
    }

    /**
     * What is new in after compared with before: differences and updates that matter (not marked ignore, not expected
     * client-only or server-only), one readable line each ("Only on the server: Create (create-6.0.10.jar)"). Empty when
     * nothing is new or before is the very first result.
     */
    public static List<String> newSince(JsonObject before, JsonObject after) {
        if (before == null || !before.has("checkedMs") || after == null || !after.has("checkedMs")) return List.of();
        if (!ModChangelogs.str(before, "setting").equals(ModChangelogs.str(after, "setting"))) return List.of();   // another pack
        Map<String, String> was = lines(before), now = lines(after);
        List<String> out = new ArrayList<>();
        for (var e : now.entrySet()) if (!was.containsKey(e.getKey())) out.add(e.getValue());
        return out;
    }

    private static Map<String, String> lines(JsonObject s) {
        Map<String, String> out = new LinkedHashMap<>();
        Map<String, String> marks = new HashMap<>();
        if (s.get("sideOverrides") instanceof JsonObject so) for (var e : so.entrySet()) marks.put(e.getKey(), e.getValue().getAsString());
        java.util.function.BiConsumer<String, java.util.function.Function<JsonObject, String>> each = (list, fmt) -> {
            if (!(s.get(list) instanceof JsonArray a)) return;
            for (JsonElement el : a) {
                if (!(el instanceof JsonObject m)) continue;
                String pid = m.has("projectId") ? m.get("projectId").getAsString() : "";
                String mark = marks.getOrDefault(pid, ""), side = mark.isEmpty() ? ModChangelogs.str(m, "side") : mark.equals("both") ? "" : mark;
                if (mark.equals("ignore") || (list.equals("packOnly") && side.equals("client")) || (list.equals("serverOnly") && side.equals("server"))) continue;
                String line = fmt.apply(m);
                if (line != null) out.put(list + ":" + pid + ":" + line, line);
            }
        };
        each.accept("versions", m -> "Other version: " + ModChangelogs.str(m, "project") + " (server " + ModChangelogs.str(m, "serverFile") + ", pack " + ModChangelogs.str(m, "packFile") + ")");
        each.accept("packOnly", m -> "Only in the pack: " + ModChangelogs.str(m, "project") + " (" + ModChangelogs.str(m, "file") + ")");
        each.accept("serverOnly", m -> "Only on the server: " + ModChangelogs.str(m, "project") + " (" + ModChangelogs.str(m, "file") + ")");
        for (String list : new String[]{"packUpdates", "versions", "packOnly"})
            each.accept(list, m -> m.get("update") instanceof JsonObject u ? "Update for the pack: " + ModChangelogs.str(m, "project") + " " + ModChangelogs.str(u, "name") : null);
        return out;
    }

    public long checkedMs() {
        JsonObject s = state;
        return s.has("checkedMs") ? s.get("checkedMs").getAsLong() : 0;
    }

    /** What the setting points at: project id or slug, and a pinned file id (or -1). Null when it is not understood. */
    record Ref(long projectId, String slug, long fileId) {
    }

    static Ref parse(String setting) {
        String s = setting == null ? "" : setting.strip();
        if (s.isEmpty()) return null;
        if (s.matches("\\d{1,12}")) return new Ref(Long.parseLong(s), null, -1);
        Matcher m = PAGE.matcher(s);
        if (m.matches()) return new Ref(-1, m.group(1), m.group(2) == null ? -1 : Long.parseLong(m.group(2)));
        if (s.matches("[a-z0-9-]{1,100}")) return new Ref(-1, s, -1);
        return null;
    }

    /**
     * Compares now (blocking; downloads up to the pack's manifest, so it may take a while: never on the server thread).
     * gameVersion and neoforge describe the server. A failure keeps the last result and records the error.
     */
    public synchronized void compare(CurseForge cf, String setting, List<Jar> jars, String gameVersion, String neoforge, long now) {
        JsonObject out;
        try {
            out = run(cf, setting, jars, gameVersion, neoforge, now);
        } catch (IOException | RuntimeException e) {
            out = state.deepCopy();
            out.addProperty("error", "The client pack could not be compared: " + (e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage()));
            out.addProperty("errorMs", now);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        out.addProperty("setting", setting == null ? "" : setting.strip());
        state = out;
        try {
            SuspectsRunner.writeAtomic(file, out + "\n");
        } catch (IOException ignored) {
        }
    }

    private JsonObject run(CurseForge cf, String setting, List<Jar> jars, String gameVersion, String neoforge, long now) throws IOException, InterruptedException {
        Ref ref = parse(setting);
        if (ref == null)
            throw new IOException("clientPack in config.json is not a CurseForge modpack link or project id");
        String key = cf == null ? "" : cf.key();
        if (key.isEmpty()) throw new IOException("no CurseForge API key set (Settings)");
        HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();

        // the pack and the file to use
        JsonObject pack;
        if (ref.projectId() > 0) {
            pack = data(CurseForge.call(http, key, "GET", "/mods/" + ref.projectId(), null));
        } else {
            JsonElement r = CurseForge.call(http, key, "GET", "/mods/search?gameId=" + CurseForge.MINECRAFT + "&classId=" + MODPACKS
                    + "&slug=" + URLEncoder.encode(ref.slug(), StandardCharsets.UTF_8), null);
            JsonArray a = r instanceof JsonObject o && o.get("data") instanceof JsonArray d ? d : new JsonArray();
            pack = a.isEmpty() ? null : a.get(0).getAsJsonObject();
        }
        if (pack == null || !pack.has("id")) throw new IOException("CurseForge does not know that modpack");
        long packId = pack.get("id").getAsLong();
        if (pack.has("classId") && pack.get("classId").getAsInt() != MODPACKS)
            throw new IOException("\"" + ModChangelogs.str(pack, "name") + "\" is not a modpack on CurseForge");
        JsonObject pf;
        if (ref.fileId() > 0) pf = data(CurseForge.call(http, key, "GET", "/mods/" + packId + "/files/" + ref.fileId(), null));
        else pf = newestFile(pack);
        if (pf == null || !pf.has("id")) throw new IOException("the modpack has no file to compare with");
        long packFileId = pf.get("id").getAsLong();

        JsonObject manifest = manifest(http, pf);
        JsonArray mfFiles = manifest.get("files") instanceof JsonArray a ? a : new JsonArray();
        if (mfFiles.size() > MAX_PACK_FILES) throw new IOException("the pack lists more than " + MAX_PACK_FILES + " files");

        // the server's jars by fingerprint
        Map<Long, Jar> byPrint = new LinkedHashMap<>();
        for (Jar j : jars.subList(0, Math.min(MAX_JARS, jars.size()))) {
            long f = CurseForge.fingerprint(j.file());
            if (f >= 0) byPrint.putIfAbsent(f, j);
        }
        record ServerHit(Jar jar, long projectId, JsonObject file) {
        }
        Map<Long, ServerHit> serverByProject = new LinkedHashMap<>();
        Set<Jar> known = new HashSet<>();
        if (!byPrint.isEmpty()) {
            JsonObject req = new JsonObject();
            JsonArray prints = new JsonArray();
            byPrint.keySet().forEach(prints::add);
            req.add("fingerprints", prints);
            JsonElement fp = CurseForge.call(http, key, "POST", "/fingerprints/" + CurseForge.MINECRAFT, req);
            JsonArray matches = fp instanceof JsonObject o && o.get("data") instanceof JsonObject d && d.get("exactMatches") instanceof JsonArray a ? a : new JsonArray();
            for (JsonElement e : matches) {
                if (!(e instanceof JsonObject mt) || !(mt.get("file") instanceof JsonObject f) || !mt.has("id")) continue;
                Jar j = byPrint.get(f.has("fileFingerprint") ? f.get("fileFingerprint").getAsLong() : -1);
                if (j == null) continue;
                known.add(j);
                serverByProject.putIfAbsent(mt.get("id").getAsLong(), new ServerHit(j, mt.get("id").getAsLong(), f));
            }
        }

        // the pack's entries: project -> file id (and whether it is required)
        Map<Long, long[]> packEntries = new LinkedHashMap<>();
        for (JsonElement e : mfFiles) {
            if (!(e instanceof JsonObject x) || !x.has("projectID") || !x.has("fileID")) continue;
            boolean required = !x.has("required") || x.get("required").getAsBoolean();
            packEntries.putIfAbsent(x.get("projectID").getAsLong(), new long[]{x.get("fileID").getAsLong(), required ? 1 : 0});
        }
        Set<Long> projectIds = new LinkedHashSet<>(packEntries.keySet());
        projectIds.addAll(serverByProject.keySet());
        Map<Long, JsonObject> projects = fetch(http, key, "/mods", "modIds", projectIds);
        Set<Long> packFileIds = new LinkedHashSet<>();
        packEntries.values().forEach(v -> packFileIds.add(v[0]));
        // newer releases of the pack's mods for the pack's Minecraft version and loader
        String packGame = manifest.get("minecraft") instanceof JsonObject mc0 ? ModChangelogs.str(mc0, "version") : "";
        if (packGame.isEmpty()) packGame = gameVersion == null ? "" : gameVersion;
        int loaderType = loaderType(manifest);
        Map<Long, Long> newer = new HashMap<>();   // project -> newest release file id
        for (var e : packEntries.entrySet()) {
            JsonObject proj = projects.get(e.getKey());
            if (proj == null || !(proj.get("latestFilesIndexes") instanceof JsonArray idx)) continue;
            long best = -1;
            for (JsonElement x : idx) {
                if (!(x instanceof JsonObject o) || !packGame.equals(ModChangelogs.str(o, "gameVersion"))) continue;
                if (loaderType > 0 && (!o.has("modLoader") || !o.get("modLoader").isJsonPrimitive() || o.get("modLoader").getAsInt() != loaderType)) continue;
                if (o.has("releaseType") && o.get("releaseType").getAsInt() != 1) continue;
                long fid = o.get("fileId").getAsLong();
                if (fid > e.getValue()[0] && fid > best) best = fid;
            }
            if (best > 0) {
                newer.put(e.getKey(), best);
                packFileIds.add(best);
            }
        }
        Map<Long, JsonObject> files = fetch(http, key, "/mods/files", "fileIds", packFileIds);
        JsonArray packUpdates = new JsonArray(), matched = new JsonArray();

        JsonArray versions = new JsonArray(), packOnly = new JsonArray(), serverOnly = new JsonArray(), unknown = new JsonArray();
        int same = 0, ignored = 0;
        for (var e : packEntries.entrySet()) {
            long pid = e.getKey(), fid = e.getValue()[0];
            JsonObject proj = projects.get(pid), f = files.get(fid);
            if (proj != null && proj.has("classId") && proj.get("classId").getAsInt() != MODS) {
                ignored++;   // resource packs, shaders and the like
                continue;
            }
            JsonObject upd = null;
            Long nf = newer.get(pid);
            if (nf != null && files.get(nf) instanceof JsonObject nfo) {
                upd = new JsonObject();
                upd.addProperty("name", fileName(nfo));
                upd.addProperty("date", ModChangelogs.str(nfo, "fileDate"));
                String site = proj != null && proj.get("links") instanceof JsonObject l ? ModChangelogs.str(l, "websiteUrl") : "";
                if (SITE.matcher(site).matches()) upd.addProperty("link", site + "/files/" + nf);
            }
            ServerHit s = serverByProject.get(pid);
            if (s != null) {
                long sid = s.file().get("id").getAsLong();
                if (sid == fid) {
                    same++;
                    if (upd == null) {   // for searching the table
                        JsonObject v = entry(proj, pid);
                        v.addProperty("file", f == null ? "file " + fid : fileName(f));
                        v.add("modIds", ids(s.jar()));
                        matched.add(v);
                    } else {
                        JsonObject v = entry(proj, pid);
                        v.addProperty("file", f == null ? "file " + fid : fileName(f));
                        v.add("update", upd);
                        v.add("modIds", ids(s.jar()));
                        packUpdates.add(v);
                    }
                    continue;
                }
                JsonObject v = entry(proj, pid);
                if (upd != null && !(nf != null && nf <= sid)) v.add("update", upd);   // not when the server already has it or newer
                v.addProperty("serverFile", fileName(s.file()));
                v.addProperty("packFile", f == null ? "file " + fid : fileName(f));
                v.addProperty("newer", sid > fid ? "server" : "pack");   // file ids grow over time
                v.add("modIds", ids(s.jar()));
                versions.add(v);
            } else {
                JsonObject v = entry(proj, pid);
                v.addProperty("file", f == null ? "file " + fid : fileName(f));
                String sd = f == null ? "" : side(f);
                String link = v.has("link") ? v.get("link").getAsString() : "";
                if (sd.isEmpty() && KNOWN_CLIENT.contains(link.substring(link.lastIndexOf('/') + 1))) sd = "client";
                v.addProperty("side", sd);
                if (e.getValue()[1] == 0) v.addProperty("optional", true);
                if (upd != null) v.add("update", upd);
                packOnly.add(v);
            }
        }
        for (ServerHit s : serverByProject.values()) {
            if (packEntries.containsKey(s.projectId())) continue;
            JsonObject proj = projects.get(s.projectId());
            JsonObject v = entry(proj, s.projectId());
            v.addProperty("file", fileName(s.file()));
            v.addProperty("side", side(s.file()));
            v.add("modIds", ids(s.jar()));
            serverOnly.add(v);
        }
        for (Jar j : jars) if (!known.contains(j) && unknown.size() < 300) unknown.add(String.join(", ", j.modIds()));
        JsonObject out = new JsonObject();
        out.addProperty("checkedMs", now);
        JsonObject p = new JsonObject();
        p.addProperty("name", ModChangelogs.clip(ModChangelogs.str(pack, "name"), 100));
        p.addProperty("version", ModChangelogs.clip(fileName(pf), 100));
        p.addProperty("fileDate", ModChangelogs.str(pf, "fileDate"));
        p.addProperty("pinned", ref.fileId() > 0);
        String site = pack.get("links") instanceof JsonObject l ? ModChangelogs.str(l, "websiteUrl") : "";
        if (SITE.matcher(site).matches()) p.addProperty("link", site + "/files/" + packFileId);
        if (manifest.get("minecraft") instanceof JsonObject mc) {
            p.addProperty("minecraft", ModChangelogs.clip(ModChangelogs.str(mc, "version"), 30));
            if (mc.get("modLoaders") instanceof JsonArray ls) for (JsonElement l : ls)
                if (l instanceof JsonObject lo && (!lo.has("primary") || lo.get("primary").getAsBoolean())) {
                    p.addProperty("loader", ModChangelogs.clip(ModChangelogs.str(lo, "id"), 40));
                    break;
                }
        }
        out.add("pack", p);
        JsonObject srv = new JsonObject();
        srv.addProperty("minecraft", gameVersion == null ? "" : gameVersion);
        srv.addProperty("loader", neoforge == null || neoforge.isEmpty() ? "neoforge" : "neoforge-" + neoforge);
        out.add("server", srv);
        out.addProperty("same", same);
        out.addProperty("ignored", ignored);
        out.add("versions", sortByName(versions));
        out.add("packOnly", sortByName(packOnly));
        out.add("serverOnly", sortByName(serverOnly));
        out.add("unknown", unknown);
        out.add("packUpdates", sortByName(packUpdates));
        out.add("matched", sortByName(matched));
        return out;
    }

    /** CurseForge's loader number for the pack's primary loader (NeoForge 6, Forge 1, Fabric 4, Quilt 5), or -1. */
    private static int loaderType(JsonObject manifest) {
        if (!(manifest.get("minecraft") instanceof JsonObject mc) || !(mc.get("modLoaders") instanceof JsonArray ls)) return -1;
        for (JsonElement l : ls) {
            if (!(l instanceof JsonObject lo) || (lo.has("primary") && !lo.get("primary").getAsBoolean())) continue;
            String id = ModChangelogs.str(lo, "id").toLowerCase(Locale.ROOT);
            if (id.startsWith("neoforge")) return 6;
            if (id.startsWith("forge")) return 1;
            if (id.startsWith("fabric")) return 4;
            if (id.startsWith("quilt")) return 5;
        }
        return -1;
    }

    /** The newest file of the pack: a release when there is one, never a server pack. */
    private static JsonObject newestFile(JsonObject pack) {
        JsonObject rel = null, any = null;
        if (pack.get("latestFiles") instanceof JsonArray a) for (JsonElement e : a) {
            if (!(e instanceof JsonObject f) || !f.has("id")) continue;
            if (f.has("isServerPack") && f.get("isServerPack").getAsBoolean()) continue;
            long id = f.get("id").getAsLong();
            boolean release = !f.has("releaseType") || f.get("releaseType").getAsInt() == 1;
            if (release && (rel == null || id > rel.get("id").getAsLong())) rel = f;
            if (any == null || id > any.get("id").getAsLong()) any = f;
        }
        return rel != null ? rel : any;
    }

    /**
     * Reads manifest.json from the pack zip while it downloads, and stops there. Only CurseForge's download servers.
     */
    private static JsonObject manifest(HttpClient http, JsonObject pf) throws IOException, InterruptedException {
        long fid = pf.get("id").getAsLong();
        String url = ModChangelogs.str(pf, "downloadUrl");
        if (url.isEmpty()) {   // the author turned off third-party downloads: the CDN address follows a fixed pattern
            String name = ModChangelogs.str(pf, "fileName");
            if (name.isEmpty()) throw new IOException("the pack file cannot be downloaded");
            url = "https://edge.forgecdn.net/files/" + (fid / 1000) + "/" + (fid % 1000) + "/" + URLEncoder.encode(name, StandardCharsets.UTF_8).replace("+", "%20");
        }
        for (int hop = 0; hop < 5; hop++) {
            URI u = URI.create(url);
            if (!"https".equals(u.getScheme()) || u.getHost() == null || !DOWNLOAD_HOSTS.contains(u.getHost()))
                throw new IOException("the pack download is not on CurseForge's servers");
            HttpRequest req = HttpRequest.newBuilder(u).timeout(Duration.ofSeconds(30)).header("User-Agent", "CrashForensics (Minecraft server mod)").GET().build();
            HttpResponse<InputStream> r = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream in = r.body()) {
                int st = r.statusCode();
                if (st >= 300 && st < 400) {
                    url = r.headers().firstValue("Location").orElseThrow(() -> new IOException("bad redirect"));
                    url = u.resolve(url).toString();
                    continue;
                }
                if (st != 200) throw new IOException("the pack download answered HTTP " + st);
                ZipInputStream zip = new ZipInputStream(new Limited(in, MAX_DOWNLOAD, System.currentTimeMillis() + 300_000));
                ZipEntry e;
                while ((e = zip.getNextEntry()) != null) {
                    if (!e.getName().equals("manifest.json")) continue;
                    byte[] data = zip.readNBytes(MAX_MANIFEST + 1);
                    if (data.length > MAX_MANIFEST) throw new IOException("the pack's manifest.json is too large");
                    try {
                        return JsonParser.parseString(new String(data, StandardCharsets.UTF_8)).getAsJsonObject();
                    } catch (RuntimeException x) {
                        throw new IOException("the pack's manifest.json could not be read");
                    }
                }
                throw new IOException("the pack file has no manifest.json (not a CurseForge modpack export)");
            }
        }
        throw new IOException("too many redirects for the pack download");
    }

    /** Stops reading after max bytes or once the deadline passed. */
    private static final class Limited extends FilterInputStream {
        private long left;
        private final long deadline;

        Limited(InputStream in, long max, long deadline) {
            super(in);
            this.left = max;
            this.deadline = deadline;
        }

        private void check() throws IOException {
            if (left <= 0) throw new IOException("the pack file is too large");
            if (System.currentTimeMillis() > deadline) throw new IOException("the pack download took too long");
        }

        @Override
        public int read() throws IOException {
            check();
            int b = super.read();
            if (b >= 0) left--;
            return b;
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            check();
            int n = super.read(b, off, (int) Math.min(len, left));
            if (n > 0) left -= n;
            return n;
        }
    }

    /** POSTs ids in chunks of 200 and maps the answers by id. */
    private static Map<Long, JsonObject> fetch(HttpClient http, String key, String path, String field, Collection<Long> ids) throws IOException, InterruptedException {
        Map<Long, JsonObject> out = new HashMap<>();
        List<Long> all = new ArrayList<>(ids);
        for (int i = 0; i < all.size(); i += 200) {
            JsonObject req = new JsonObject();
            JsonArray a = new JsonArray();
            all.subList(i, Math.min(all.size(), i + 200)).forEach(a::add);
            req.add(field, a);
            JsonElement r = CurseForge.call(http, key, "POST", path, req);
            if (r instanceof JsonObject o && o.get("data") instanceof JsonArray d)
                for (JsonElement e : d) if (e instanceof JsonObject x && x.has("id")) out.put(x.get("id").getAsLong(), x);
        }
        return out;
    }

    private static JsonObject data(JsonElement e) {
        return e instanceof JsonObject o && o.get("data") instanceof JsonObject d ? d : null;
    }

    private static JsonObject entry(JsonObject proj, long pid) {
        JsonObject v = new JsonObject();
        v.addProperty("projectId", pid);
        v.addProperty("project", proj == null ? "CurseForge project " + pid : ModChangelogs.clip(ModChangelogs.str(proj, "name"), 100));
        String site = proj != null && proj.get("links") instanceof JsonObject l ? ModChangelogs.str(l, "websiteUrl") : "";
        if (SITE.matcher(site).matches()) v.addProperty("link", site);
        return v;
    }

    private static String fileName(JsonObject f) {
        String n = ModChangelogs.str(f, "displayName");
        if (n.isEmpty()) n = ModChangelogs.str(f, "fileName");
        return ModChangelogs.clip(n, 100);
    }

    /** "client" or "server" when the file is tagged for only that side on CurseForge, else "". */
    private static String side(JsonObject f) {
        boolean client = false, server = false;
        if (f.get("gameVersions") instanceof JsonArray a) for (JsonElement e : a) {
            String s = e.isJsonPrimitive() ? e.getAsString() : "";
            if (s.equalsIgnoreCase("Client")) client = true;
            if (s.equalsIgnoreCase("Server")) server = true;
        }
        return client && !server ? "client" : server && !client ? "server" : "";
    }

    private static JsonArray ids(Jar j) {
        JsonArray a = new JsonArray();
        j.modIds().forEach(a::add);
        return a;
    }

    private static JsonArray sortByName(JsonArray a) {
        List<JsonObject> l = new ArrayList<>();
        a.forEach(e -> l.add(e.getAsJsonObject()));
        l.sort(Comparator.comparing(o -> ModChangelogs.str(o, "project").toLowerCase(Locale.ROOT)));
        JsonArray out = new JsonArray();
        l.forEach(out::add);
        return out;
    }
}
