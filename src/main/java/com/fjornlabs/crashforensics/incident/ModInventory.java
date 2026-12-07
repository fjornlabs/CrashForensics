package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.IncidentView;
import com.fjornlabs.crashforensics.core.SuspectsRunner;
import com.google.gson.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The server's mod list, staff-written mod rules (mod-rules.json) and the mod lists that players' companions sent in
 * (client-mods.json, untrusted). Compares server and client lists to explain failed joins.
 */
public final class ModInventory {
    public static final int MAX_MODS = 3000;
    public static final int MAX_PLAYERS = 500;
    private static final Pattern ID = Pattern.compile("[a-z0-9_.-]{1,64}");
    private static final Pattern VERSION = Pattern.compile("[A-Za-z0-9._+~\\-]{0,64}");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{3,16}");
    private static final Pattern UUID_P = Pattern.compile("[0-9a-fA-F]{8}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{4}-?[0-9a-fA-F]{12}");

    public record Hit(String ruleId, String severity, String message, String scope) {
    }

    private record ClientList(String name, String uuid, long atMs, Map<String, String> mods, JsonObject env) {
    }

    private final Path rulesFile;
    private final Path clientFile;
    private final Consumer<String> warn;
    private volatile Map<String, String> serverMods = Map.of();
    private final Map<String, ClientList> clients = new LinkedHashMap<>();   // key = lower-case name; guarded by this

    public ModInventory(Path rulesFile, Path clientFile, Consumer<String> warn) {
        this.rulesFile = rulesFile;
        this.clientFile = clientFile;
        this.warn = warn;
    }

    // ------------------------------------------------------------ server list

    /**
     * entries like "create 6.0.8" (id, space, version).
     */
    public void setServerMods(List<String> entries) {
        serverMods = parse(entries);
    }

    public Map<String, String> serverMods() {
        return serverMods;
    }

    /**
     * Validates untrusted "id version" strings. Bad entries are dropped.
     */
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
                if (NAME.matcher(name).matches())
                    clients.put(name.toLowerCase(), new ClientList(name, p.has("uuid") ? p.get("uuid").getAsString() : "", p.get("atMs").getAsLong(), parse(raw), cleanEnv(p.get("env"))));
            }
        } catch (IOException | RuntimeException e) {
            warn.accept("client-mods.json could not be read, starting empty: " + e.getClass().getSimpleName());
        }
    }

    /**
     * Stores a player's mod list (untrusted: validated and bounded). Throws Refused on a bad request.
     */
    public synchronized int putClientMods(JsonObject body, long nowMs) {
        if (body.get("schema") == null || !body.get("schema").isJsonPrimitive() || body.get("schema").getAsInt() != 1)
            throw new Refused("unsupported format");
        if (!(body.get("player") instanceof JsonObject pl)) throw new Refused("missing player");
        String name = pl.has("name") && pl.get("name").isJsonPrimitive() ? pl.get("name").getAsString() : "";
        if (!NAME.matcher(name).matches()) throw new Refused("bad player name");
        String uuid = pl.has("uuid") && pl.get("uuid").isJsonPrimitive() ? pl.get("uuid").getAsString() : "";
        if (!uuid.isEmpty() && !UUID_P.matcher(uuid).matches()) throw new Refused("bad player id");
        if (!(body.get("mods") instanceof JsonArray arr) || arr.isEmpty() || arr.size() > MAX_MODS)
            throw new Refused("1 to " + MAX_MODS + " mods expected");
        List<String> raw = new ArrayList<>();
        for (JsonElement e : arr)
            if (e.isJsonPrimitive() && e.getAsJsonPrimitive().isString()) raw.add(e.getAsString());
        Map<String, String> mods = parse(raw);
        if (mods.isEmpty()) throw new Refused("no valid mod entries");
        String key = name.toLowerCase();
        clients.remove(key);
        clients.put(key, new ClientList(name, uuid, nowMs, mods, cleanEnv(body.get("env"))));
        while (clients.size() > MAX_PLAYERS) clients.remove(clients.keySet().iterator().next());
        saveLocked();
        return mods.size();
    }

    /** Forgets a player's uploaded mod list (deleting their data). True when there was one. */
    public synchronized boolean removeClient(String name) {
        boolean had = clients.remove(name == null ? "" : name.toLowerCase()) != null;
        if (had) saveLocked();
        return had;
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
            if (c.env().size() > 0) p.add("env", c.env());
            players.add(p);
        }
        JsonObject o = new JsonObject();
        o.add("players", players);
        try {
            SuspectsRunner.writeAtomic(clientFile, o.toString());
        } catch (IOException e) {
            warn.accept("could not write client-mods.json: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------ comparison

    /** Null when nothing is known about this player's mods. */
    /**
     * The system info a client sent with its mod list (untrusted): only known keys, cut to size, numbers bounded.
     */
    private static JsonObject cleanEnv(JsonElement e) {
        JsonObject out = new JsonObject();
        if (!(e instanceof JsonObject in)) return out;
        for (String k : new String[]{"java", "os", "gpu"})
            if (in.get(k) instanceof JsonPrimitive p && p.isString())
                out.addProperty(k, Text.note(p.getAsString(), 120));
        for (String k : new String[]{"maxMemoryMb", "processors"}) {
            try {
                if (in.has(k)) out.addProperty(k, Math.max(0, Math.min(1_048_576, in.get(k).getAsLong())));
            } catch (RuntimeException ignored) {
            }
        }
        return out;
    }

    /**
     * The marked groups of envStats as alerts: {key, dimension, group, players, incidents, perPlayer, average, sev}. The key
     * ("sys:memory/under-4-gb") is what SuspectBoard dismisses by. High from 2.5 times the average, otherwise medium.
     */
    public static JsonArray envAlerts(JsonObject stats) {
        JsonArray out = new JsonArray();
        if (stats == null || !(stats.get("groups") instanceof JsonObject g)) return out;
        double avg = stats.get("average").getAsDouble();
        for (var dim : g.entrySet())
            for (JsonElement e : dim.getValue().getAsJsonArray()) {
                JsonObject r = e.getAsJsonObject();
                if (!r.get("flag").getAsBoolean()) continue;
                JsonObject a = new JsonObject();
                String group = r.get("group").getAsString();
                a.addProperty("key", "sys:" + dim.getKey() + "/" + group.toLowerCase().replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", ""));
                a.addProperty("dimension", dim.getKey());
                a.addProperty("group", group);
                a.addProperty("players", r.get("players").getAsInt());
                a.addProperty("incidents", r.get("incidents").getAsInt());
                a.addProperty("perPlayer", r.get("perPlayer").getAsDouble());
                a.addProperty("average", avg);
                a.addProperty("days", stats.get("days").getAsInt());
                a.addProperty("sev", r.get("perPlayer").getAsDouble() >= 2.5 * avg ? "high" : "medium");
                out.add(a);
            }
        return out;
    }

    private static String envStr(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : null;
    }

    /**
     * Buckets for the statistics.
     */
    static String memoryBucket(long mb) {
        return mb <= 0 ? null : mb < 4096 ? "under 4 GB" : mb < 6144 ? "4-6 GB" : mb < 8192 ? "6-8 GB" : "8 GB or more";
    }

    static String gpuBucket(String gpu) {
        if (gpu == null || gpu.isBlank()) return null;
        String g = gpu.toLowerCase();
        if (g.contains("nvidia") || g.contains("geforce") || g.contains("rtx") || g.contains("gtx") || g.contains("quadro"))
            return "NVIDIA";
        if (g.contains("amd") || g.contains("radeon") || g.contains("ati ")) return "AMD";
        if (g.contains("intel") || g.contains("iris") || g.contains("uhd graphics")) return "Intel";
        if (g.contains("apple") || g.matches(".*\\bm[1-9]\\b.*")) return "Apple";
        return "other";
    }

    static String osBucket(String os) {
        if (os == null || os.isBlank()) return null;
        String o = os.toLowerCase();
        return o.startsWith("windows") ? "Windows" : o.startsWith("linux") ? "Linux" : o.startsWith("mac") ? "macOS" : "other";
    }

    static String javaBucket(String javaVersion) {
        if (javaVersion == null || javaVersion.isBlank()) return null;
        Matcher m = Pattern.compile("^(\\d+)").matcher(javaVersion.strip());
        return m.find() ? "Java " + m.group(1) : null;
    }

    /**
     * Crashes per player by system: every player who sent a mod list (also those who never crashed) is one sample; their
     * incidents in the last `days` days are counted (server crashes and incidents without a player are left out). A group
     * with at least 3 players, 3 incidents and at least 1.5 times the average rate is flagged.
     */
    public synchronized JsonObject envStats(List<IncidentView> views, long nowMs, int days) {
        long from = nowMs - days * 86_400_000L;
        Map<String, Integer> incidentsByPlayer = new HashMap<>();
        for (var v : views) {
            if (v.timeMs() < from || v.name() == null || v.name().isEmpty() || "server".equals(v.category())) continue;
            incidentsByPlayer.merge(v.name().toLowerCase(), 1, Integer::sum);
        }
        String[] dims = {"memory", "gpu", "os", "java"};
        Map<String, Map<String, int[]>> groups = new LinkedHashMap<>();   // dim -> bucket -> {players, incidents}
        for (String d : dims) groups.put(d, new TreeMap<>());
        int players = 0, incidents = 0;
        for (var e : clients.entrySet()) {
            JsonObject env = e.getValue().env();
            if (env.size() == 0) continue;
            int n = incidentsByPlayer.getOrDefault(e.getKey(), 0);
            players++;
            incidents += n;
            String[] b = {memoryBucket(env.has("maxMemoryMb") ? env.get("maxMemoryMb").getAsLong() : 0), gpuBucket(envStr(env, "gpu")), osBucket(envStr(env, "os")), javaBucket(envStr(env, "java"))};
            for (int i = 0; i < dims.length; i++)
                if (b[i] != null) {
                    int[] c = groups.get(dims[i]).computeIfAbsent(b[i], k -> new int[2]);
                    c[0]++;
                    c[1] += n;
                }
        }
        double avg = players == 0 ? 0 : (double) incidents / players;
        JsonObject o = new JsonObject();
        o.addProperty("days", days);
        o.addProperty("players", players);
        o.addProperty("incidents", incidents);
        o.addProperty("average", Math.round(avg * 100) / 100.0);
        JsonObject g = new JsonObject();
        for (String d : dims) {
            JsonArray a = new JsonArray();
            for (var b : groups.get(d).entrySet()) {
                JsonObject x = new JsonObject();
                double rate = (double) b.getValue()[1] / b.getValue()[0];
                x.addProperty("group", b.getKey());
                x.addProperty("players", b.getValue()[0]);
                x.addProperty("incidents", b.getValue()[1]);
                x.addProperty("perPlayer", Math.round(rate * 100) / 100.0);
                x.addProperty("flag", b.getValue()[0] >= 3 && avg > 0 && rate >= 1.5 * avg && b.getValue()[1] >= 3);
                a.add(x);
            }
            g.add(d, a);
        }
        o.add("groups", g);
        return o;
    }

    /**
     * A copy of this player's latest uploaded mod list (id -> version), or null.
     */
    public synchronized Map<String, String> clientMods(String name) {
        ClientList c = clients.get(name == null ? "" : name.toLowerCase());
        return c == null ? null : new TreeMap<>(c.mods());
    }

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
            else if (!cv.equals(e.getValue())) {
                JsonObject d = new JsonObject();
                d.addProperty("id", e.getKey());
                d.addProperty("server", e.getValue());
                d.addProperty("client", cv);
                different.add(d);
            }
        }
        for (var e : c.mods().entrySet())
            if (!serverMods.containsKey(e.getKey()))
                onlyClient.add(e.getKey() + (e.getValue().isEmpty() ? "" : " " + e.getValue()));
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

    /**
     * Creates an empty mod-rules.json with a description, if there is none.
     */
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

    public record Rules(List<JsonObject> list, List<String> problems) {
    }

    private static final Pattern MOD_ID = Pattern.compile("[a-z][a-z0-9_.-]{1,63}");
    private static final Pattern RULE_ID = Pattern.compile("[A-Za-z0-9._-]{1,60}");

    /**
     * The whole file, or a new one with its description. Refused if the file is broken (fix it by hand first).
     */
    private JsonObject rulesFileObject() {
        try {
            if (!Files.isRegularFile(rulesFile)) {
                ensureRulesFile();
            }
            if (Files.size(rulesFile) > 500_000)
                throw new Refused("mod-rules.json is too large to edit from the panel.");
            JsonObject o = JsonParser.parseString(Files.readString(rulesFile, StandardCharsets.UTF_8)).getAsJsonObject();
            if (!(o.get("rules") instanceof JsonArray)) o.add("rules", new JsonArray());
            return o;
        } catch (IOException | RuntimeException e) {
            if (e instanceof Refused r) throw r;
            throw new Refused("mod-rules.json could not be read (syntax error?). Fix the file by hand first.");
        }
    }

    private static String mod(JsonObject in, String k, String label) {
        String v = in.has(k) && in.get(k).isJsonPrimitive() ? in.get(k).getAsString().strip().toLowerCase() : "";
        if (!MOD_ID.matcher(v).matches())
            throw new Refused(label + " must be a mod id like create or sodium (lower case, as shown in the Mods tab).");
        return v;
    }

    /**
     * Adds or replaces one mod rule from the panel form: {id?, type, mods (conflict, comma-separated or array), mod,
     * needs (requires), version (minVersion), severity, scope, message}. Validated; unknown fields are dropped.
     * Returns the id. Thread-safe with the readers (they only read the file).
     */
    public synchronized String saveModRule(JsonObject in) {
        JsonObject first = buildModRule(in);
        String id = first.get("id").getAsString();
        JsonObject file = rulesFileObject();
        JsonArray rules = file.getAsJsonArray("rules"), out = new JsonArray();
        boolean replaced = false;
        for (JsonElement e : rules) {
            if (e instanceof JsonObject o && o.has("id") && o.get("id").getAsString().equals(id)) {
                out.add(first);
                replaced = true;
            } else out.add(e);
        }
        if (!replaced) {
            if (out.size() >= 200) throw new Refused("There are already 200 mod rules.");
            out.add(first);
        }
        file.add("rules", out);
        writeRules(file);
        return id;
    }

    /**
     * The checks of {@link #saveModRule} without saving (for the Share preview).
     */
    public void checkModRule(JsonObject in) {
        buildModRule(in);
    }

    private static JsonObject buildModRule(JsonObject in) {
        String type = in.has("type") ? in.get("type").getAsString() : "";
        JsonObject r = new JsonObject();
        r.addProperty("type", type);
        switch (type) {
            case "conflict" -> {
                List<String> mods = new ArrayList<>();
                if (in.get("mods") instanceof JsonArray a) {
                    for (JsonElement e : a) mods.add(e.getAsString());
                } else if (in.has("mods"))
                    for (String s : in.get("mods").getAsString().split("[,\\s]+")) if (!s.isBlank()) mods.add(s);
                JsonArray out = new JsonArray();
                for (String m : mods) {
                    JsonObject x = new JsonObject();
                    x.addProperty("m", m);
                    String v = mod(x, "m", "Each mod");
                    if (!out.contains(new JsonPrimitive(v))) out.add(v);
                }
                if (out.size() < 2 || out.size() > 10) throw new Refused("A conflict needs 2 to 10 different mods.");
                r.add("mods", out);
            }
            case "requires" -> {
                r.addProperty("mod", mod(in, "mod", "The mod"));
                r.addProperty("needs", mod(in, "needs", "The needed mod"));
            }
            case "minVersion" -> {
                r.addProperty("mod", mod(in, "mod", "The mod"));
                String v = in.has("version") ? in.get("version").getAsString().strip() : "";
                if (v.isEmpty() || v.length() > 40 || !v.matches("[A-Za-z0-9._+-]+"))
                    throw new Refused("The version must look like 6.0.4 (letters, digits, . + - _).");
                r.addProperty("version", v);
            }
            default -> throw new Refused("The type must be conflict, requires or minVersion.");
        }
        String sev = in.has("severity") ? in.get("severity").getAsString() : "warn";
        r.addProperty("severity", List.of("error", "warn", "info").contains(sev) ? sev : "warn");
        String scope = in.has("scope") ? in.get("scope").getAsString() : "both";
        r.addProperty("scope", List.of("server", "client", "both").contains(scope) ? scope : "both");
        String msg = in.has("message") && in.get("message").isJsonPrimitive() ? Text.note(in.get("message").getAsString(), 300).replace('\n', ' ').strip() : "";
        if (!msg.isEmpty()) r.addProperty("message", msg);
        String id = in.has("id") && in.get("id").isJsonPrimitive() ? in.get("id").getAsString().strip() : "";
        if (id.isEmpty()) id = switch (type) {
            case "conflict" ->
                    "conflict-" + String.join("-", r.getAsJsonArray("mods").asList().stream().map(JsonElement::getAsString).toList());
            case "requires" -> r.get("mod").getAsString() + "-needs-" + r.get("needs").getAsString();
            default -> r.get("mod").getAsString() + "-min-" + r.get("version").getAsString();
        };
        if (id.length() > 60) id = id.substring(0, 60);
        if (!RULE_ID.matcher(id).matches())
            throw new Refused("The rule name may only use letters, digits, dot, dash and underscore.");
        JsonObject first = new JsonObject();
        first.addProperty("id", id);
        for (var e : r.entrySet()) first.add(e.getKey(), e.getValue());
        return first;
    }

    public synchronized void deleteModRule(String id) {
        JsonObject file = rulesFileObject();
        JsonArray out = new JsonArray();
        boolean found = false;
        for (JsonElement e : file.getAsJsonArray("rules")) {
            if (e instanceof JsonObject o && o.has("id") && o.get("id").getAsString().equals(id)) {
                found = true;
                continue;
            }
            out.add(e);
        }
        if (!found)
            throw new Refused("That mod rule is not in mod-rules.json (it may have no name: edit the file by hand).");
        file.add("rules", out);
        writeRules(file);
    }

    private void writeRules(JsonObject file) {
        try {
            SuspectsRunner.writeAtomic(rulesFile, new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(file) + "\n");
        } catch (IOException e) {
            throw new Refused("Could not save mod-rules.json (disk problem; see the server log).");
        }
    }

    /**
     * For the Rules tab: the rules as in the file (with names), problems, and the file name.
     */
    public JsonObject modRulesJson() {
        Rules r = readRules();
        JsonObject o = new JsonObject();
        JsonArray a = new JsonArray();
        r.list().forEach(a::add);
        o.add("rules", a);
        JsonArray p = new JsonArray();
        r.problems().forEach(p::add);
        o.add("problems", p);
        o.addProperty("file", rulesFile.getFileName().toString());
        return o;
    }

    public Rules readRules() {
        List<JsonObject> out = new ArrayList<>();
        List<String> problems = new ArrayList<>();
        try {
            if (!Files.isRegularFile(rulesFile) || Files.size(rulesFile) > 500_000) return new Rules(out, problems);
            JsonObject o = JsonParser.parseString(Files.readString(rulesFile, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonElement r = o.get("rules");
            if (!(r instanceof JsonArray arr)) return new Rules(out, problems);
            int n = 0;
            for (JsonElement e : arr) {
                n++;
                if (!(e instanceof JsonObject ro)) {
                    problems.add("rule " + n + " is not an object");
                    continue;
                }
                String type = str(ro, "type");
                String id = str(ro, "id").isEmpty() ? "rule-" + n : str(ro, "id");
                boolean ok = switch (type) {
                    case "conflict" -> ro.get("mods") instanceof JsonArray a && a.size() >= 2;
                    case "requires" -> !str(ro, "mod").isEmpty() && !str(ro, "needs").isEmpty();
                    case "minVersion" -> !str(ro, "mod").isEmpty() && !str(ro, "version").isEmpty();
                    default -> false;
                };
                if (!ok) {
                    problems.add("rule \"" + id + "\" has an unknown type or missing fields");
                    continue;
                }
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
            String sev = switch (str(r, "severity")) {
                case "error", "warn", "info" -> str(r, "severity");
                default -> "warn";
            };
            String type = str(r, "type"), id = str(r, "id"), custom = str(r, "message");
            String msg = null;
            switch (type) {
                case "conflict" -> {
                    List<String> present = new ArrayList<>();
                    for (JsonElement m : r.getAsJsonArray("mods"))
                        if (mods.containsKey(m.getAsString().toLowerCase())) present.add(m.getAsString().toLowerCase());
                    if (present.size() >= 2)
                        msg = "These mods are installed together: " + String.join(", ", present) + ".";
                }
                case "requires" -> {
                    String m = str(r, "mod").toLowerCase(), need = str(r, "needs").toLowerCase();
                    if (mods.containsKey(m) && !mods.containsKey(need))
                        msg = m + " is installed but " + need + " is not.";
                }
                case "minVersion" -> {
                    String m = str(r, "mod").toLowerCase();
                    String v = mods.get(m);
                    if (v != null && compareVersions(v, str(r, "version")) < 0)
                        msg = m + " " + v + " is older than " + str(r, "version") + ".";
                }
                default -> {
                }
            }
            if (msg != null) hits.add(new Hit(id, sev, custom.isEmpty() ? msg : custom + " (" + msg + ")", scope));
        }
        return hits;
    }

    /**
     * Compares dotted numbers (1.10 > 1.9); non-numeric parts compare as text. Good enough for mod versions.
     */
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

    /**
     * What each server mod declares in its mods.toml: modId -> [{mod, type, versions, side, reason?}] (set at start).
     */
    private volatile JsonObject serverDependencies = new JsonObject();

    /**
     * "[1.2,)" -> "1.2 or newer", "[1.2,1.3)" -> "1.2 up to (not including) 1.3", "[1.2]" -> "exactly 1.2", "" or "*" -> "any version".
     */
    public static String versionRangeText(String range) {
        String r = range == null ? "" : range.strip();
        if (r.isEmpty() || r.equals("*") || r.equals("null") || r.equals("[0,)")) return "any version";
        Matcher m = Pattern.compile("^([\\[(])([^,\\])]*)(?:,([^\\])]*))?([\\])])$").matcher(r);
        if (!m.matches()) return r;
        String lo = m.group(2).strip(), hi = m.group(3) == null ? null : m.group(3).strip();
        if (hi == null) return "exactly " + lo;
        if (hi.isEmpty())
            return lo.isEmpty() ? "any version" : m.group(1).equals("[") ? lo + " or newer" : "newer than " + lo;
        if (lo.isEmpty()) return "older than " + hi;
        return lo + " up to " + hi + (m.group(4).equals(")") ? " (not including)" : "");
    }

    public void setServerDependencies(JsonObject deps) {
        serverDependencies = deps == null ? new JsonObject() : deps;
    }

    public synchronized JsonObject snapshot() {
        JsonObject o = new JsonObject();
        JsonArray mods = new JsonArray();
        JsonObject deps = serverDependencies;
        // reverse: which server mods need this one
        Map<String, JsonArray> neededBy = new HashMap<>();
        for (var e : deps.entrySet())
            for (JsonElement d : e.getValue().getAsJsonArray()) {
                JsonObject dj = d.getAsJsonObject();
                if (!"required".equals(dj.get("type").getAsString())) continue;
                JsonObject r = new JsonObject();
                r.addProperty("mod", e.getKey());
                r.addProperty("versions", dj.get("versions").getAsString());
                neededBy.computeIfAbsent(dj.get("mod").getAsString(), k -> new JsonArray()).add(r);
            }
        serverMods.forEach((id, v) -> {
            JsonObject m = new JsonObject();
            m.addProperty("id", id);
            m.addProperty("version", v);
            if (deps.get(id) instanceof JsonArray a && !a.isEmpty()) m.add("dependencies", a);
            if (neededBy.containsKey(id)) m.add("neededBy", neededBy.get(id));
            mods.add(m);
        });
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
        o.addProperty("rule", h.ruleId());
        o.addProperty("severity", h.severity());
        o.addProperty("message", h.message());
        o.addProperty("scope", h.scope());
        return o;
    }

    private static String str(JsonObject o, String k) {
        JsonElement e = o.get(k);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : "";
    }
}
