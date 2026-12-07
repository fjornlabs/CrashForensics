package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.analyzer.RuleSet;
import com.google.gson.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Staff-editable rules in crash-forensics/rules.json, changed from the panel. Every rule is validated by the real
 * rule loader before it is written (bad regex, bad severity...), and fields the panel does not edit (extract, groupBy,
 * context, scope...) are kept when a rule is updated. A rule with the id of a built-in rule overrides it; an entry
 * {"id": "...", "disabled": true} switches a built-in rule off. Editing a built-in rule from the panel saves a full copy
 * of it here (so its other fields are kept); deleting that copy resets the rule to the built-in version. Thread-safe.
 */
public final class StaffRules {
    public static final int MAX_RULES = 200;
    private static final int MAX_FILE_BYTES = 900_000;
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();
    private static final Set<String> EDITABLE = Set.of("id", "severity", "role", "scope", "applies", "match", "ignoreCase", "title", "explanation", "action", "notes");

    private final Path file;
    private static volatile Map<String, JsonObject> builtins;

    public StaffRules(Path file) {
        this.file = file;
    }

    /**
     * The built-in rules from the jar, raw, by id. Loaded once; empty if the resource is missing or broken.
     */
    private static Map<String, JsonObject> builtins() {
        Map<String, JsonObject> b = builtins;
        if (b != null) return b;
        Map<String, JsonObject> m = new LinkedHashMap<>();
        try (InputStream in = RuleSet.class.getResourceAsStream(RuleSet.BUILTIN_RESOURCE)) {
            if (in != null && JsonParser.parseString(new String(in.readNBytes(MAX_FILE_BYTES * 2), StandardCharsets.UTF_8)) instanceof JsonObject root
                    && root.get("rules") instanceof JsonArray a) {
                for (JsonElement e : a)
                    if (e instanceof JsonObject o && o.get("id") != null && o.get("id").isJsonPrimitive())
                        m.put(o.get("id").getAsString(), o);
            }
        } catch (IOException | RuntimeException ignored) {
        }
        builtins = b = Collections.unmodifiableMap(m);
        return b;
    }

    public static Set<String> builtinIds() {
        return builtins().keySet();
    }

    /**
     * A copy of the built-in rule with this id, or null.
     */
    public static JsonObject builtin(String id) {
        JsonObject o = builtins().get(id);
        return o == null ? null : o.deepCopy();
    }

    /**
     * What an edit of this id starts from: the staff entry if there is one (not a bare "disabled" entry), else the built-in rule.
     */
    public synchronized JsonObject base(String id) {
        try {
            for (JsonElement e : read())
                if (e.isJsonObject() && id.equals(str(e.getAsJsonObject(), "id", 80)) && !isStub(e.getAsJsonObject()))
                    return e.getAsJsonObject();
        } catch (Refused ignored) {
        }
        return builtin(id);
    }

    private JsonArray read() {
        try {
            if (!Files.isRegularFile(file)) return new JsonArray();
            if (Files.size(file) > MAX_FILE_BYTES)
                throw new Refused("rules.json is too large to edit from the panel. Edit the file directly.");
            JsonElement e = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8));
            if (e.isJsonObject() && e.getAsJsonObject().get("rules") instanceof JsonArray a) return a;
            throw new Refused("rules.json is not in the expected format. Fix the file by hand first.");
        } catch (IOException | RuntimeException ex) {
            if (ex instanceof Refused r) throw r;
            throw new Refused("rules.json could not be read (it may have a syntax error). Fix the file by hand first.");
        }
    }

    private void write(JsonArray a) {
        JsonObject root = new JsonObject();
        root.add("rules", a);
        String text = GSON.toJson(root) + "\n";
        if (text.length() > MAX_FILE_BYTES) throw new Refused("rules.json would become too large.");
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new Refused("Could not save rules.json (disk problem; see the server log).");
        }
    }

    private static String str(JsonObject o, String k, int max) {
        JsonElement e = o.get(k);
        String s = e != null && e.isJsonPrimitive() ? e.getAsString() : "";
        s = Text.note(s, max);
        return s;
    }

    /**
     * Builds one rule object from the panel's form fields, merging over an existing rule so other fields survive.
     */
    private static JsonObject build(JsonObject in, JsonObject old) {
        JsonObject r = old != null ? old.deepCopy() : new JsonObject();
        r.remove("disabled");
        r.addProperty("id", str(in, "id", 80));
        r.addProperty("severity", str(in, "severity", 20).isEmpty() ? "warn" : str(in, "severity", 20));
        r.addProperty("role", str(in, "role", 20).isEmpty() ? "info" : str(in, "role", 20));
        String scope = str(in, "scope", 10);
        if (!scope.isEmpty()) r.addProperty("scope", scope);
        String match = in.has("match") && in.get("match").isJsonPrimitive() ? in.get("match").getAsString().strip() : "";
        if (match.contains("\n") || match.contains("\r")) throw new Refused("The pattern must be on one line.");
        r.addProperty("match", match);
        if (in.has("ignoreCase") && in.get("ignoreCase").isJsonPrimitive() && in.get("ignoreCase").getAsBoolean())
            r.addProperty("ignoreCase", true);
        else r.remove("ignoreCase");
        String applies = str(in, "applies", 10);
        r.remove("applies");
        JsonArray ap = new JsonArray();
        if (applies.equals("log")) ap.add("log");
        else if (applies.equals("crash")) ap.add("crash-report");
        if (ap.size() > 0) r.add("applies", ap);
        r.addProperty("title", str(in, "title", 200));
        r.addProperty("explanation", str(in, "explanation", 1500));
        r.addProperty("action", str(in, "action", 1500));
        String notes = str(in, "notes", 1500);
        if (notes.isBlank()) r.remove("notes");
        else r.addProperty("notes", notes);
        return r;
    }

    /**
     * Throws Refused with the loader's own message if the rule is not valid.
     */
    public static JsonObject validate(JsonObject in, JsonObject old) {
        JsonObject r = build(in, old);
        if (r.get("title").getAsString().isEmpty()) r.addProperty("title", r.get("id").getAsString());
        JsonObject root = new JsonObject();
        JsonArray a = new JsonArray();
        a.add(r);
        root.add("rules", a);
        RuleSet rs = RuleSet.fromJson(GSON.toJson(root), "rule");
        if (!rs.problems().isEmpty())
            throw new Refused(rs.problems().get(0).replaceFirst("^rule: ", "").replaceFirst("^rule .*? ignored: ", ""));
        if (rs.rules().size() != 1) throw new Refused("That rule was not accepted.");
        return r;
    }

    /**
     * Adds or replaces the staff rule with this id (the id of a built-in rule overrides it).
     */
    public synchronized void save(JsonObject in) {
        String id = str(in, "id", 80);
        JsonArray rules = read();
        int at = -1;
        for (int i = 0; i < rules.size(); i++)
            if (rules.get(i).isJsonObject() && id.equals(str(rules.get(i).getAsJsonObject(), "id", 80))) at = i;
        JsonObject old = at >= 0 ? rules.get(at).getAsJsonObject() : null;
        // First edit of a built-in rule: start from its full definition so fields the panel does not show (extract, groupBy, context...) survive.
        JsonObject start = old != null && !isStub(old) ? old : builtin(id);
        JsonObject r = validate(in, start);
        if (old != null && isOff(old)) r.addProperty("disabled", true);   // editing never re-enables a rule
        if (at >= 0) rules.set(at, r);
        else {
            if (rules.size() >= MAX_RULES) throw new Refused("There are already " + MAX_RULES + " staff rules.");
            rules.add(r);
        }
        write(rules);
    }

    /**
     * A full rule from another server (Share), checked by the real rule loader. A rule with the same id is replaced only when
     * replace is set. apply = false only says what would happen. Returns "new", "changed" (replaced), "kept" (differs, not
     * replaced) or "same".
     */
    public synchronized String importRule(JsonObject in, boolean replace, boolean apply) {
        JsonObject r = in.deepCopy();
        String id = str(r, "id", 80);
        if (!id.matches("[A-Za-z0-9._-]{1,80}")) throw new Refused("A rule with a bad id.");
        for (String k : new String[]{"title", "explanation", "action", "notes"})
            if (r.has(k) && r.get(k).isJsonPrimitive())
                r.addProperty(k, Text.note(r.get(k).getAsString(), k.equals("title") ? 200 : 1500));
        r.remove("disabled");
        JsonObject root = new JsonObject();
        JsonArray one = new JsonArray();
        one.add(r);
        root.add("rules", one);
        if (GSON.toJson(root).length() > 50_000) throw new Refused("Rule " + id + " is too large.");
        RuleSet rs = RuleSet.fromJson(GSON.toJson(root), "rule");
        if (!rs.problems().isEmpty() || rs.rules().size() != 1)
            throw new Refused("Rule " + id + ": " + (rs.problems().isEmpty() ? "not accepted" : rs.problems().get(0).replaceFirst("^rule: ", "").replaceFirst("^rule .*? ignored: ", "")));
        JsonArray rules = read();
        int at = -1;
        for (int i = 0; i < rules.size(); i++)
            if (rules.get(i).isJsonObject() && id.equals(str(rules.get(i).getAsJsonObject(), "id", 80))) at = i;
        JsonObject old = at >= 0 && !isStub(rules.get(at).getAsJsonObject()) ? rules.get(at).getAsJsonObject() : null;
        if (old == null) {
            JsonObject bi = builtin(id);
            if (bi != null && bi.equals(r)) return "same";
            if (at < 0 && rules.size() >= MAX_RULES)
                throw new Refused("There are already " + MAX_RULES + " staff rules.");
            if (apply) {
                if (at >= 0) rules.set(at, r);
                else rules.add(r);
                write(rules);
            }
            return "new";
        }
        JsonObject cmp = old.deepCopy();
        cmp.remove("disabled");
        if (cmp.equals(r)) return "same";
        if (!replace) return "kept";
        if (apply) {
            if (isOff(old)) r.addProperty("disabled", true);
            rules.set(at, r);
            write(rules);
        }
        return "changed";
    }

    /**
     * Removes the staff rule (or the "disabled" entry) with this id.
     */
    public synchronized void delete(String id) {
        JsonArray rules = read();
        JsonArray keep = new JsonArray();
        boolean found = false;
        for (JsonElement e : rules) {
            if (e.isJsonObject() && id.equals(str(e.getAsJsonObject(), "id", 80))) {
                found = true;
                continue;
            }
            keep.add(e);
        }
        if (!found) throw new Refused("That rule is not in rules.json.");
        write(keep);
    }

    private static boolean isOff(JsonObject o) {
        return o.has("disabled") && o.get("disabled").isJsonPrimitive() && o.get("disabled").getAsBoolean();
    }

    private static boolean isStub(JsonObject o) {
        return isOff(o) && o.size() <= 2;
    }

    /**
     * Switches a rule off (disabled=true) or back on: a staff rule is flagged, a built-in rule gets a small "disabled" entry.
     */
    public synchronized void setDisabled(String id, boolean disabled) {
        if (!id.matches("[A-Za-z0-9._-]{1,80}")) throw new Refused("bad rule id");
        JsonArray rules = read();
        JsonArray keep = new JsonArray();
        boolean handled = false;
        for (JsonElement e : rules) {
            if (e.isJsonObject() && id.equals(str(e.getAsJsonObject(), "id", 80))) {
                JsonObject o = e.getAsJsonObject();
                if (isStub(o)) {
                    handled = true;
                    if (!disabled) continue;
                }          // built-in entry: keep or drop
                else {
                    if (disabled) o.addProperty("disabled", true);
                    else o.remove("disabled");
                    handled = true;
                }   // staff rule: flag it
            }
            keep.add(e);
        }
        if (disabled && !handled) {
            if (keep.size() >= MAX_RULES) throw new Refused("There are already " + MAX_RULES + " staff rules.");
            JsonObject stub = new JsonObject();
            stub.addProperty("id", id);
            stub.addProperty("disabled", true);
            keep.add(stub);
        }
        write(keep);
    }

    /**
     * Raw staff rules (without disabled entries) and the ids of disabled rules, for the panel.
     */
    public synchronized JsonObject snapshot() {
        JsonObject o = new JsonObject();
        JsonArray staff = new JsonArray(), off = new JsonArray();
        try {
            for (JsonElement e : read()) {
                if (!e.isJsonObject()) continue;
                JsonObject r = e.getAsJsonObject();
                if (isStub(r)) {
                    if (r.has("id")) off.add(r.get("id").getAsString());
                } else staff.add(r);   // includes disabled staff rules (flag "disabled": true)
            }
        } catch (Refused ex) {
            o.addProperty("fileProblem", ex.getMessage());
        }
        o.add("staff", staff);
        o.add("disabled", off);
        return o;
    }
}
