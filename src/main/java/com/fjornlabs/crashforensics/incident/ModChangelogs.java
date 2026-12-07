package com.fjornlabs.crashforensics.incident;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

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
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Where a mod version's changes can be read. For each mod jar the SHA-1 checksum is sent to Modrinth's public API
 * (api.modrinth.com, no key, one request for all of them); a match gives the exact version, its changelog and its page.
 * Mods not on Modrinth get the homepage their own mods.toml declares. Only checksums leave the server, never names or
 * addresses. Bounded: 200 jars, 10 s timeouts, 4 MB answers, changelogs cut to 3000 characters.
 */
public final class ModChangelogs {
    /**
     * A mod's jar and the homepage its mods.toml declares (may be empty).
     */
    public record Jar(String modId, Path file, String homepage) {
    }

    private static final String API = "https://api.modrinth.com/v2";
    private static final int MAX_JARS = 200, MAX_CHANGELOG = 3000, MAX_ANSWER = 4 * 1024 * 1024;

    private ModChangelogs() {
    }

    /**
     * @param online ask Modrinth; false = homepage links only
     * @return modId -> {source ("modrinth" or "homepage"), link, and from Modrinth: project, versionName, changelog}
     */
    public static Map<String, JsonObject> lookup(List<Jar> jars, boolean online, Consumer<String> log) {
        return lookup(jars, online, "modrinth", null, log);
    }

    /**
     * source: modrinth, curseforge or both (with a CurseForge key, CurseForge's answer is preferred and Modrinth covers the
     * jars CurseForge does not know).
     */
    public static Map<String, JsonObject> lookup(List<Jar> jars, boolean online, String source, CurseForge cf, Consumer<String> log) {
        Map<String, JsonObject> out = new HashMap<>();
        Map<String, Jar> byHash = new HashMap<>();
        if (online && !"curseforge".equals(source)) for (Jar j : jars.subList(0, Math.min(MAX_JARS, jars.size()))) {
            String h = sha1(j.file);
            if (h != null) byHash.put(h, j);
        }
        if (!byHash.isEmpty()) {
            try {
                HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).followRedirects(HttpClient.Redirect.NEVER).build();
                JsonObject body = new JsonObject();
                JsonArray hashes = new JsonArray();
                byHash.keySet().forEach(hashes::add);
                body.add("hashes", hashes);
                body.addProperty("algorithm", "sha1");
                JsonElement versions = call(http, HttpRequest.newBuilder(URI.create(API + "/version_files")).POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8)).header("Content-Type", "application/json"));
                if (versions instanceof JsonObject vo && !vo.isEmpty()) {
                    // project slugs and types for the page links
                    JsonArray ids = new JsonArray();
                    for (var e : vo.entrySet())
                        if (e.getValue() instanceof JsonObject v && v.has("project_id") && !ids.contains(v.get("project_id")))
                            ids.add(v.get("project_id"));
                    Map<String, JsonObject> projects = new HashMap<>();
                    JsonElement pr = call(http, HttpRequest.newBuilder(URI.create(API + "/projects?ids=" + URLEncoder.encode(ids.toString(), StandardCharsets.UTF_8))).GET());
                    if (pr instanceof JsonArray pa) for (JsonElement p : pa)
                        if (p instanceof JsonObject po && po.has("id")) projects.put(po.get("id").getAsString(), po);
                    for (var e : vo.entrySet()) {
                        Jar j = byHash.get(e.getKey());
                        if (j == null || !(e.getValue() instanceof JsonObject v)) continue;
                        JsonObject p = projects.get(str(v, "project_id"));
                        String slug = p == null ? str(v, "project_id") : str(p, "slug");
                        String type = p == null ? "mod" : str(p, "project_type").isEmpty() ? "mod" : str(p, "project_type");
                        if (!slug.matches("[A-Za-z0-9_.-]{1,80}") || !str(v, "id").matches("[A-Za-z0-9]{1,40}") || !type.matches("[a-z]{1,20}"))
                            continue;
                        JsonObject info = new JsonObject();
                        info.addProperty("source", "modrinth");
                        info.addProperty("link", "https://modrinth.com/" + type + "/" + slug + "/version/" + str(v, "id"));
                        info.addProperty("versionsLink", "https://modrinth.com/" + type + "/" + slug + "/versions");
                        if (p != null) info.addProperty("project", clip(str(p, "title"), 100));
                        info.addProperty("versionName", clip(str(v, "version_number"), 80));
                        String cl = str(v, "changelog").strip();
                        if (!cl.isEmpty()) info.addProperty("changelog", clip(cl, MAX_CHANGELOG));
                        out.put(j.modId, info);
                    }
                }
            } catch (IOException | RuntimeException e) {
                log.accept("mod changelogs: Modrinth could not be asked (" + e.getClass().getSimpleName() + "); homepage links only");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        if (online && !"modrinth".equals(source) && cf != null && cf.hasKey()) {
            List<Jar> rest = jars;
            if (!rest.isEmpty()) {
                try {
                    out.putAll(cf.lookup(rest, null, true));   // replaces Modrinth's answer for the mods CurseForge knows
                } catch (IOException | RuntimeException e) {
                    log.accept("mod changelogs: CurseForge could not be asked (" + e.getMessage() + ")");
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }
        }
        for (Jar j : jars) {
            if (out.containsKey(j.modId)) continue;
            String h = j.homepage == null ? "" : j.homepage.strip();
            if (!h.matches("https?://[^\\s\"'<>]{3,300}")) continue;
            JsonObject info = new JsonObject();
            info.addProperty("source", "homepage");
            info.addProperty("link", h);
            out.put(j.modId, info);
        }
        return out;
    }

    static JsonElement call(HttpClient http, HttpRequest.Builder b) throws IOException, InterruptedException {
        HttpResponse<InputStream> r = http.send(b.timeout(Duration.ofSeconds(10)).header("User-Agent", "CrashForensics (Minecraft server mod)").build(), HttpResponse.BodyHandlers.ofInputStream());
        try (InputStream in = r.body()) {
            if (r.statusCode() != 200) return null;
            byte[] data = in.readNBytes(MAX_ANSWER + 1);
            if (data.length > MAX_ANSWER) return null;
            return JsonParser.parseString(new String(data, StandardCharsets.UTF_8));
        }
    }

    static String sha1(Path file) {
        try {
            if (file == null || !Files.isRegularFile(file) || Files.size(file) > 512L * 1024 * 1024) return null;
            MessageDigest md = MessageDigest.getInstance("SHA-1");
            try (InputStream in = Files.newInputStream(file)) {
                byte[] buf = new byte[1 << 16];
                int n;
                while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
            }
            return HexFormat.of().formatHex(md.digest());
        } catch (IOException | NoSuchAlgorithmException | RuntimeException e) {
            return null;
        }
    }

    static String str(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }

    static String clip(String s, int max) {
        StringBuilder b = new StringBuilder();
        for (char c : s.toCharArray()) if (c == '\n' || c == '\t' || c >= 0x20) b.append(c);
        String t = b.toString();
        return t.length() <= max ? t : t.substring(0, max - 1) + "…";
    }
}
