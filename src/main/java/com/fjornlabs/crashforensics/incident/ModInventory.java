package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.SuspectsRunner;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * The server's mod list, staff-written mod rules (mod-rules.json) and the mod lists that players' companions sent in
 * (client-mods.json, untrusted). Compares server and client lists to explain failed joins. No Minecraft classes.
 */
public final class ModInventory {
    public static final int MAX_MODS = 3000;
    public static final int MAX_PLAYERS = 500;
    private static final Pattern ID = Pattern.compile("[a-z0-9_.-]{1,64}");
    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9._+~\\-]{0,64}");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{3,16}");
    private static final Pattern UUID_P = Pattern.compile("[0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12}");

    public record Hit(String ruleId, String severity, String message, String scope) {}
    private record ClientList(String name, String uuid, long atMs, Map<String, String> mods) {}

    private final Path rulesFile;
    private final Path clientFile;
    private final java.util.function.Consumer<String> warn;
    private volatile Map<String, String> serverMods = Map.of();
    private final Map<String, ClientList> clients = new LinkedHashMap<>();   // key = lower-case name; guarded by this

    public ModInventory(Path rulesFile, Path clientFile, java.util.function.Consumer<String> warn) {
        this.rulesFile = rulesFile; this.clientFile = clientFile; this.warn = warn;
    }

    // ------------------------------------------------------------ server list

    /** entries like "create 6.0.8" (id, space, version). */
    public void setServerMods(List<String> entries) { serverMods = parse(entries); }

    public Map<String, String> serverMods() { return serverMods; }

    /** Validates untrusted "id version" strings. Bad entries are dropped. */
    public static Map<String, String> parse(List<String> entries) {
        Map<String, String> m = new TreeMap<>();
        for (String e : entries) {
            if (e == null || m.size() >= MAX_MODS) continue;
            String t = e.strip();
            int sp = t.indexOf(' ');
            String id = (sp < 0 ? t : t.substring(0, sp)).toLowerCase();
            String v = sp < 0 ? "" : t.substring(sp + 1).strip();
            if (ID.matcher(id).matches() && VERSION.matcher(v).matches()) m.put(id, v);
        }
        return m;
    }

    // ------------------------------------------------------------ client lists

    public synchronized void load() {
        if (clientFile == null || !Files.isRegularFile(clientFile)) return;
        try {
            if (Files.size(clientFile) > 20_000_000) return;
            JsonObject o = JsonParser.parseString(Files.readString(clientFile, StandardCharsets.UTF_8)).getAsJsonObject();
            for (JsonElement e : o.getAsJsonArray("players")) {
                JsonObject p = e.getAsJsonObject();
                List<String> raw = new ArrayList<>();
                for (JsonElement m : p.getAsJsonArray("mods")) raw.add(m.getAsString());
                String name = p.get("name").getAsString();
                if (NAME.matcher(name).matches()) clients.put(name.toLowerCase(), new ClientList(name, p.has("uuid") ? p.get("uuid").getAsString() : "", p.get("atMs").getAsLong(), parse(raw)));
            }
        } catch (IOException | RuntimeException e) {
            warn.accept("client-mods.json could not be read, starting empty: " + e.getClass().getSimpleName());
        }
    }

    /** Stores a player's mod list (untrusted: validated and bounded). Throws Refused on a bad request. */
    public synchronized int putClientMods(JsonObject body, long nowMs) {
        if (body.get("schema") == null || !body.get("schema").isJsonPrimitive() || body.get("schema").getAsInt() != 1) throw new Refused("unsupported format");
        if (!(body.get("player") instanceof JsonObject pl)) throw new Refused("missing player");
        String name = pl.has("name") && pl.get("name").isJsonPrimitive() ? pl.get("name").getAsString() : "";
        if (!NAME.matcher(name).matches()) throw new Refused("bad player name");
        String uuid = pl.has("uuid") && pl.get("uuid").isJsonPrimitive() ? pl.get("uuid").getAsString() : "";
        if (!uuid.isEmpty() && !UUID_P.matcher(uuid).matches()) throw new Refused("bad player id");
        if (!(body.get("mods") instanceof JsonArray arr) || arr.isEmpty() || arr.size() > MAX_MODS) throw new Refused("1 to " + MAX_MODS + " mods expected");
        List<String> raw = new ArrayList<>();
        for (JsonElement e : arr) if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) raw.add(e.getAsString());
        Map<String, String> mods = parse(raw);
        if (mods.isEmpty()) throw new Refused("no valid mod entries");
        String key = name.toLowerCase();
        clients.remove(key);
        clients.put(key, new ClientList(name, uuid, nowMs, mods));
        while (clients.size() > MAX_PLAYERS) clients.remove(clients.keySet().iterator().next());
        saveLocked();
        return mods.size();
    }

    private void saveLocked() {
        if (clientFile == null) return;
        JsonArray players = new JsonArray();
        for (ClientList c : clients.values()) {
            JsonObject p = new JsonObject();
            p.addProperty("name", c.name());
            if (!c.uuid().isEmpty()) p.addProperty("uuid", c.uuid());
            p.addProperty("atMs", c.atMs());
            JsonArray mods = new JsonArray();
            c.mods().forEach((id, v) -> mods.add(v.isEmpty() ? id : id + " " + v));
            p.add("mods", mods);
            players.add(p);
        }
        JsonObject o = new JsonObject();
        o.add("players", players);
        try { SuspectsRunner.writeAtomic(clientFile, o.toString()); } catch (IOException e) { warn.accept("could not write client-mods.json: " + e.getMessage()); }
    }

    // ------------------------------------------------------------ comparison

    /** Null when nothing is known about this player's mods. */
    public synchronized JsonObject diffFor(String name, String uuid, long nowMs) {
        ClientList c = clients.get(name == null ? "" : name.toLowerCase());
        if (c == null) return null;
        JsonObject o = new JsonObject();
        o.addProperty("ageMs", Math.max(0, nowMs - c.atMs()));
        o.addProperty("clientMods", c.mods().size());
        o.addProperty("serverMods", serverMods.size());
        JsonArray onlyServer = new JsonArray(), onlyClient = new JsonArray(), different = new JsonArray();
        for (var e : serverMods.entrySet()) {
            String cv = c.mods().get(e.getKey());
            if (cv == null) onlyServer.add(e.getKey() + (e.getValue().isEmpty() ? "" : " " + e.getValue()));
            else if (!cv.equals(e.getValue())) { JsonObject d = new JsonObject(); d.addProperty("id", e.getKey()); d.addProperty("server", e.getValue()); d.addProperty("client", cv); different.add(d); }
        }
        for (var e : c.mods().entrySet()) if (!serverMods.containsKey(e.getKey())) onlyClient.add(e.getKey() + (e.getValue().isEmpty() ? "" : " " + e.getValue()));
        o.add("onlyOnServer", onlyServer);
        o.add("onlyOnClient", onlyClient);
        o.add("differentVersion", different);
        o.addProperty("same", onlyServer.isEmpty() && onlyClient.isEmpty() && different.isEmpty());
        JsonArray hits = new JsonArray();
        for (Hit h : evaluate(c.mods(), "client")) hits.add(hitJson(h));
        o.add("ruleHits", hits);
        return o;
    }

    // ------------------------------------------------------------ rules

    /** Creates an empty mod-rules.json with a description, if there is none. */
    public void ensureRulesFile() {
        try {
            if (Files.exists(rulesFile)) return;
            JsonObject o = new JsonObject();
            o.addProperty("_about", "Your own mod rules. Types: \"conflict\" {mods:[a,b]} warns when both are installed; \"requires\" {mod, needs} warns when mod is installed without needs; \"minVersion\" {mod, version} warns when mod is older. Optional: severity (error|warn|info), scope (server|client|both, default both), message. Mod ids are the lower-case ids shown in the Mods tab. Changes apply without a restart.");
            JsonArray rules = new JsonArray();
            o.add("rules", rules);
            SuspectsRunner.writeAtomic(rulesFile, new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(o) + "\n");
        } catch (IOException e) {
            warn.accept("could not create mod-rules.json: " + e.getMessage());
        }
    }

    public record Rules(List<JsonObject> list, List<String> problems) {}

    public Rules readRules() {
        List<JsonObject> out = new ArrayList<>(); List<String> problems = new ArrayList<>();
        try {
            if (!Files.isRegularFile(rulesFile) || Files.size(rulesFile) > 500_000) return new Rules(out, problems);
            JsonObject o = JsonParser.parseString(Files.readString(rulesFile, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonElement r = o.get("rules");
            if (!(r instanceof JsonArray arr)) return new Rules(out, problems);
            int n = 0;
            for (JsonElement e : arr) {
                n++;
                if (!(e instanceof JsonObject ro)) { problems.add("rule " + n + " is not an object"); continue; }
                String type = str(ro, "type");
                String id = str(ro, "id").isEmpty() ? "rule-" + n : str(ro, "id");
                boolean ok = switch (type) {
                    case "conflict" -> ro.get("mods") instanceof JsonArray a && a.size() >= 2;
                    case "requires" -> !str(ro, "mod").isEmpty() && !str(ro, "needs").isEmpty();
                    case "minVersion" -> !str(ro, "mod").isEmpty() && !str(ro, "version").isEmpty();
                    default -> false;
                };
                if (!ok) { problems.add("rule \"" + id + "\" has an unknown type or missing fields"); continue; }
                ro.addProperty("id", id);
                out.add(ro);
            }
        } catch (IOException | RuntimeException e) {
            problems.add("mod-rules.json could not be read: " + e.getClass().getSimpleName());
        }
        return new Rules(out, problems);
    }

    public List<Hit> evaluate(Map<String, String> mods, String scope) {
        List<Hit> hits = new ArrayList<>();
        for (JsonObject r : readRules().list()) {
            String rs = str(r, "scope").isEmpty() ? "both" : str(r, "scope");
            if (!rs.equals("both") && !rs.equals(scope)) continue;
            String sev = switch (str(r, "severity")) { case "error", "warn", "info" -> str(r, "severity"); default -> "warn"; };
            String type = str(r, "type"), id = str(r, "id"), custom = str(r, "message");
            String msg = null;
            switch (type) {
                case "conflict" -> {
                    List<String> present = new ArrayList<>();
                    for (JsonElement m : r.getAsJsonArray("mods")) if (mods.containsKey(m.getAsString().toLowerCase())) present.add(m.getAsString().toLowerCase());
                    if (present.size() >= 2) msg = "These mods are installed together: " + String.join(", ", present) + ".";
                }
                case "requires" -> {
                    String m = str(r, "mod").toLowerCase(), need = str(r, "needs").toLowerCase();
                    if (mods.containsKey(m) && !mods.containsKey(need)) msg = m + " is installed but " + need + " is not.";
                }
                case "minVersion" -> {
                    String m = str(r, "mod").toLowerCase();
                    String v = mods.get(m);
                    if (v != null && compareVersions(v, str(r, "version")) < 0) msg = m + " " + v + " is older than " + str(r, "version") + ".";
                }
                default -> { }
            }
            if (msg != null) hits.add(new Hit(id, sev, custom.isEmpty() ? msg : custom + " (" + msg + ")", scope));
        }
        return hits;
    }

    /** Compares dotted numbers (1.10 > 1.9); non-numeric parts compare as text. Good enough for mod versions. */
    public static int compareVersions(String a, String b) {
        String[] x = a.split("[.+\\-~_]"), y = b.split("[.+\\-~_]");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            String p = i < x.length ? x[i] : "0", q = i < y.length ? y[i] : "0";
            boolean pn = p.matches("\\d{1,9}"), qn = q.matches("\\d{1,9}");
            int c = pn && qn ? Integer.compare(Integer.parseInt(p), Integer.parseInt(q)) : p.compareTo(q);
            if (c != 0) return c;
        }
        return 0;
    }

    // ------------------------------------------------------------ panel snapshot

    public synchronized JsonObject snapshot() {
        JsonObject o = new JsonObject();
        JsonArray mods = new JsonArray();
        serverMods.forEach((id, v) -> { JsonObject m = new JsonObject(); m.addProperty("id", id); m.addProperty("version", v); mods.add(m); });
        o.add("mods", mods);
        JsonArray hits = new JsonArray();
        for (Hit h : evaluate(serverMods, "server")) hits.add(hitJson(h));
        o.add("hits", hits);
        Rules rules = readRules();
        JsonArray problems = new JsonArray();
        rules.problems().forEach(problems::add);
        o.add("problems", problems);
        o.addProperty("ruleCount", rules.list().size());
        o.addProperty("rulesFile", rulesFile.getFileName().toString());
        return o;
    }

    private static JsonObject hitJson(Hit h) {
        JsonObject o = new JsonObject();
        o.addProperty("rule", h.ruleId()); o.addProperty("severity", h.severity()); o.addProperty("message", h.message()); o.addProperty("scope", h.scope());
        return o;
    }

    private static String str(JsonObject o, String k) {
        JsonElement e = o.get(k);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : "";
    }
}
