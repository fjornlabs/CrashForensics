package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.SuspectsRunner;
import com.google.gson.*;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.function.Consumer;

/**
 * Which server mods have a newer version on Modrinth for this loader and Minecraft version. Only the jars' SHA-1
 * checksums are sent (three requests for all mods: the installed versions, the newest release and the newest version of
 * any kind). A newer full release is an update; a newer beta or alpha is listed apart as "beta available". Nothing is
 * downloaded or installed. Kept in crash-forensics/mod-updates.json so the panel has it after a restart.
 */
public final class ModUpdates {
    private static final String API = "https://api.modrinth.com/v2";
    private static final int MAX_JARS = 300;

    private final Path file;
    private final Consumer<String> warn;
    private volatile JsonObject state = new JsonObject();   // {checkedMs, loader, gameVersion, mods:{modId:{...}}, error?}

    public ModUpdates(Path file, Consumer<String> warn) {
        this.file = file;
        this.warn = warn;
        load();
    }

    public long checkedMs() {
        JsonObject s = state;
        return s.has("checkedMs") ? s.get("checkedMs").getAsLong() : 0;
    }

    /**
     * Asks Modrinth now (blocking, up to ~30 s: never on the server thread). versions: modId -> installed version (for
     * the panel when Modrinth does not know the jar).
     */
    public synchronized void check(List<ModChangelogs.Jar> jars, Map<String, String> versions, String loader, String gameVersion, long now, String source, CurseForge cf) {
        Map<String, ModChangelogs.Jar> byHash = new LinkedHashMap<>();
        for (ModChangelogs.Jar j : jars.subList(0, Math.min(MAX_JARS, jars.size()))) {
            String h = ModChangelogs.sha1(j.file());
            if (h != null) byHash.putIfAbsent(h, j);   // several mods in one jar: the first one names it
        }
        JsonObject out = new JsonObject();
        out.addProperty("checkedMs", now);
        out.addProperty("loader", loader);
        out.addProperty("gameVersion", gameVersion);
        JsonObject mods = new JsonObject();
        if (byHash.isEmpty()) {   // nothing to ask about (a dev setup, or only built-in mods): not an error
            out.add("mods", mods);
            out.addProperty("note", "No mod jar files to check: the server runs only built-in mods or mods from folders (as in a development setup).");
            state = out;
            save();
            return;
        }
        out.addProperty("source", source);
        String mrError = null, cfError = null;
        if (!source.equals("curseforge")) try {
            HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
            JsonArray hashes = new JsonArray();
            byHash.keySet().forEach(hashes::add);
            JsonObject cur = obj(post(http, "/version_files", body(hashes, null, null, null)));
            JsonObject anyNew = obj(post(http, "/version_files/update", body(hashes, loader, gameVersion, null)));
            JsonArray rel = new JsonArray();
            rel.add("release");
            JsonObject relNew = obj(post(http, "/version_files/update", body(hashes, loader, gameVersion, rel)));
            // project titles and slugs for the links
            JsonArray ids = new JsonArray();
            for (var e : cur.entrySet())
                if (e.getValue() instanceof JsonObject v && v.has("project_id") && !ids.contains(v.get("project_id")))
                    ids.add(v.get("project_id"));
            Map<String, JsonObject> projects = new HashMap<>();
            if (!ids.isEmpty()) {
                JsonElement pr = ModChangelogs.call(http, HttpRequest.newBuilder(URI.create(API + "/projects?ids=" + URLEncoder.encode(ids.toString(), StandardCharsets.UTF_8))).GET());
                if (pr instanceof JsonArray pa) for (JsonElement p : pa)
                    if (p instanceof JsonObject po && po.has("id")) projects.put(po.get("id").getAsString(), po);
            }
            for (var e : byHash.entrySet()) {
                ModChangelogs.Jar j = e.getValue();
                JsonObject m = new JsonObject();
                m.addProperty("installed", versions.getOrDefault(j.modId(), ""));
                if (!(cur.get(e.getKey()) instanceof JsonObject c)) {
                    m.addProperty("onModrinth", false);
                    mods.add(j.modId(), m);
                    continue;
                }
                m.addProperty("onModrinth", true);
                JsonObject p = projects.get(ModChangelogs.str(c, "project_id"));
                String slug = p == null ? ModChangelogs.str(c, "project_id") : ModChangelogs.str(p, "slug");
                String type = p == null || ModChangelogs.str(p, "project_type").isEmpty() ? "mod" : ModChangelogs.str(p, "project_type");
                if (!slug.matches("[A-Za-z0-9_.-]{1,80}") || !type.matches("[a-z]{1,20}")) continue;
                if (p != null) m.addProperty("project", ModChangelogs.clip(ModChangelogs.str(p, "title"), 100));
                m.addProperty("versionsLink", "https://modrinth.com/" + type + "/" + slug + "/versions");
                m.addProperty("installedName", ModChangelogs.clip(ModChangelogs.str(c, "version_number"), 80));
                String curDate = ModChangelogs.str(c, "date_published");
                m.addProperty("installedDate", curDate);
                JsonObject r = newer(relNew.get(e.getKey()), c, type, slug);
                if (r != null) {
                    r.addProperty("source", "modrinth");
                    m.add("update", r);
                }
                JsonObject a = newer(anyNew.get(e.getKey()), c, type, slug);
                if (a != null && !"release".equals(ModChangelogs.str(a, "type")) && (r == null || ModChangelogs.str(a, "date").compareTo(ModChangelogs.str(r, "date")) > 0))
                {
                    a.addProperty("source", "modrinth");
                    m.add("beta", a);
                }
                mods.add(j.modId(), m);
            }
        } catch (IOException | RuntimeException e) {
            mrError = "Modrinth could not be asked (" + why(e) + "). Check that the server can reach api.modrinth.com.";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return;
        }
        // CurseForge: every jar. With both, CurseForge's answer is preferred when it knows the mod; Modrinth only adds an
        // update or beta that CurseForge does not have, and covers the mods CurseForge does not know
        if (!source.equals("modrinth")) {
            List<ModChangelogs.Jar> rest = new ArrayList<>(byHash.values());
            if (cf == null || !cf.hasKey()) {
                if (source.equals("curseforge")) cfError = "No CurseForge API key is set (Mods tab, Updates).";
                else
                    out.addProperty("note", "Mods that are not on Modrinth can also be checked on CurseForge: add a CurseForge API key below.");
            } else if (!rest.isEmpty()) {
                try {
                    Map<String, JsonObject> found = cf.lookup(rest, gameVersion, false);
                    for (var e : found.entrySet()) {
                        JsonObject c = e.getValue();
                        if (c.has("update")) c.getAsJsonObject("update").addProperty("source", "curseforge");
                        if (c.has("beta")) c.getAsJsonObject("beta").addProperty("source", "curseforge");
                        JsonObject m = mods.get(e.getKey()) instanceof JsonObject x ? x : null;
                        if (m == null || !m.has("onModrinth") || !m.get("onModrinth").getAsBoolean()) {
                            c.addProperty("installed", versions.getOrDefault(e.getKey(), ""));
                            mods.add(e.getKey(), c);
                            continue;
                        }
                        c.addProperty("onModrinth", true);
                        c.addProperty("installed", versions.getOrDefault(e.getKey(), ""));
                        if (!c.has("update") && m.has("update")) {
                            c.add("update", m.get("update"));
                            c.remove("beta");
                        }
                        if (!c.has("update") && !c.has("beta") && m.has("beta")) c.add("beta", m.get("beta"));
                        if (!c.has("project") && m.has("project")) c.add("project", m.get("project"));
                        mods.add(e.getKey(), c);
                    }
                } catch (IOException | RuntimeException e) {
                    cfError = "CurseForge could not be asked (" + why(e) + ").";
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
            }
        }
        int found = 0;
        for (ModChangelogs.Jar j : byHash.values()) {
            JsonObject m = mods.get(j.modId()) instanceof JsonObject x ? x : null;
            if (m == null) {
                m = new JsonObject();
                m.addProperty("installed", versions.getOrDefault(j.modId(), ""));
                mods.add(j.modId(), m);
            }
            boolean known = (m.has("onModrinth") && m.get("onModrinth").getAsBoolean()) || m.has("onCurseForge");
            if (known) found++;
            else m.addProperty("notFound", true);
        }
        String error = mrError == null ? cfError : cfError == null ? mrError : mrError + " " + cfError;
        if (error != null) {
            out.addProperty("error", error + (found == 0 ? " The last result is kept." : ""));
            warn.accept("mod updates: " + error);
            if (found == 0) {   // nothing usable: keep the last good list
                JsonObject old = state;
                if (old.get("mods") instanceof JsonObject om) {
                    out.add("mods", om.deepCopy());
                    if (old.has("checkedMs")) out.addProperty("checkedMs", old.get("checkedMs").getAsLong());
                } else out.add("mods", new JsonObject());
                out.addProperty("failedMs", now);
                state = out;
                save();
                return;
            }
        }
        out.add("mods", mods);
        state = out;
        save();
    }

    private static String why(Exception e) {
        return e.getMessage() == null || e.getMessage().isBlank() ? e.getClass().getSimpleName() : ModChangelogs.clip(e.getMessage(), 160);
    }

    /**
     * The candidate as {name, type, date, link, changelog?} when it is a different, later version than the installed one; else null.
     */
    private static JsonObject newer(JsonElement candidate, JsonObject installed, String type, String slug) {
        if (!(candidate instanceof JsonObject v)) return null;
        String id = ModChangelogs.str(v, "id");
        if (id.isEmpty() || id.equals(ModChangelogs.str(installed, "id")) || !id.matches("[A-Za-z0-9]{1,40}"))
            return null;
        String date = ModChangelogs.str(v, "date_published");
        if (date.compareTo(ModChangelogs.str(installed, "date_published")) <= 0)
            return null;   // an older or equal build (e.g. the installed one is a newer beta)
        JsonObject o = new JsonObject();
        o.addProperty("name", ModChangelogs.clip(ModChangelogs.str(v, "version_number"), 80));
        o.addProperty("type", ModChangelogs.str(v, "version_type"));
        o.addProperty("date", date);
        o.addProperty("link", "https://modrinth.com/" + type + "/" + slug + "/version/" + id);
        String cl = ModChangelogs.str(v, "changelog").strip();
        if (!cl.isEmpty()) o.addProperty("changelog", ModChangelogs.clip(cl, 1500));
        return o;
    }

    private static JsonObject body(JsonArray hashes, String loader, String game, JsonArray types) {
        JsonObject b = new JsonObject();
        b.add("hashes", hashes);
        b.addProperty("algorithm", "sha1");
        if (loader != null) {
            JsonArray l = new JsonArray();
            l.add(loader);
            b.add("loaders", l);
        }
        if (game != null) {
            JsonArray g = new JsonArray();
            g.add(game);
            b.add("game_versions", g);
        }
        if (types != null) b.add("version_types", types);
        return b;
    }

    private static JsonElement post(HttpClient http, String path, JsonObject body) throws IOException, InterruptedException {
        JsonElement r = ModChangelogs.call(http, HttpRequest.newBuilder(URI.create(API + path)).POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8)).header("Content-Type", "application/json"));
        if (r == null) throw new IOException("Modrinth gave no usable answer for " + path + " (rate limit or outage?)");
        return r;
    }

    private static JsonObject obj(JsonElement e) {
        return e instanceof JsonObject o ? o : new JsonObject();
    }

    /**
     * For the panel: the last result (copy).
     */
    public JsonObject json() {
        return state.deepCopy();
    }

    private void load() {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > 5_000_000) return;
            state = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
        } catch (IOException | RuntimeException e) {
            warn.accept("mod-updates.json could not be read; it is rebuilt at the next check");
        }
    }

    private void save() {
        try {
            SuspectsRunner.writeAtomic(file, new GsonBuilder().disableHtmlEscaping().create().toJson(state) + "\n");
        } catch (IOException e) {
            warn.accept("could not save mod-updates.json: " + e.getMessage());
        }
    }
}
