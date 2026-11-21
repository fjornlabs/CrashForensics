package com.fjornlabs.crashforensics.incident;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Fixes that worked, recorded by staff when they resolve an incident (crash-forensics/fixes.json). A fix is a short text
 * plus the targets it belongs to: "rule:&lt;rule id&gt;" (an analyzer finding) or "mod:&lt;mod id&gt;" (a mod named as cause or
 * a mod difference). Recording the same text again merges into the existing fix, so its count says how often it worked.
 * Also remembers which incidents a player was already told about, so the join message is sent once per incident.
 * Plain Java, thread-safe, bounded.
 */
public final class FixStore {
    public static final int MAX_FIXES = 500, MAX_TEXT = 300, MAX_INCIDENTS = 100, MAX_TARGETS = 20, MAX_NOTIFIED = 2_000;
    public static final Pattern TARGET = Pattern.compile("(rule:[A-Za-z0-9._-]{1,80}|mod:[a-z][a-z0-9_.-]{1,63})");
    private static final Gson GSON = new GsonBuilder().disableHtmlEscaping().setPrettyPrinting().create();

    public record Use(String incident, String by, long atMs) {}
    public record Fix(String id, String text, boolean tellPlayers, Set<String> targets, List<Use> uses) {
        public int count() { return uses.size(); }
        public Use last() { return uses.get(uses.size() - 1); }
    }

    private final Path file;
    private final Consumer<String> warn;
    private final List<Fix> fixes = new ArrayList<>();
    private final Set<String> notified = new LinkedHashSet<>();

    public FixStore(Path file, Consumer<String> warn) {
        this.file = file;
        this.warn = warn;
        load();
    }

    private static String norm(String s) { return s.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT); }

    /** Records that this text fixed this incident. Merges with an existing fix of the same text. Throws Refused on bad input. */
    public synchronized Fix add(String text, boolean tellPlayers, Collection<String> targets, String incident, String by, long nowMs) {
        String t = Text.note(text == null ? "" : text, MAX_TEXT).replace('\n', ' ').replace("§", "");
        if (t.isBlank()) throw new Refused("Write what fixed it.");
        Set<String> tg = new LinkedHashSet<>();
        for (String x : targets) { if (TARGET.matcher(x).matches() && tg.size() < MAX_TARGETS) tg.add(x); }
        if (tg.isEmpty()) throw new Refused("Tick at least one finding or mod this fix belongs to.");
        Use use = new Use(incident, Text.note(by, 40), nowMs);
        for (int i = 0; i < fixes.size(); i++) {
            Fix f = fixes.get(i);
            if (!norm(f.text).equals(norm(t))) continue;
            Set<String> merged = new LinkedHashSet<>(f.targets);
            for (String x : tg) if (merged.size() < MAX_TARGETS) merged.add(x);
            List<Use> uses = new ArrayList<>(f.uses);
            uses.removeIf(u -> u.incident.equals(incident));
            uses.add(use);
            while (uses.size() > MAX_INCIDENTS) uses.remove(0);
            Fix n = new Fix(f.id, f.text, f.tellPlayers || tellPlayers, merged, uses);
            fixes.set(i, n);
            save();
            return n;
        }
        if (fixes.size() >= MAX_FIXES) throw new Refused("There are already " + MAX_FIXES + " fixes. Remove some first.");
        Fix n = new Fix(UUID.randomUUID().toString().substring(0, 8), t, tellPlayers, tg, new ArrayList<>(List.of(use)));
        fixes.add(n);
        save();
        return n;
    }

    /** Staff confirm that an existing (suggested) fix also worked for this incident: one more use, nothing else changes. */
    public synchronized Fix confirm(String id, String incident, String by, long nowMs) {
        for (int i = 0; i < fixes.size(); i++) {
            Fix f = fixes.get(i);
            if (!f.id.equals(id)) continue;
            if (f.uses.stream().anyMatch(u -> u.incident.equals(incident))) throw new Refused("This fix is already counted for this incident.");
            List<Use> uses = new ArrayList<>(f.uses);
            uses.add(new Use(incident, Text.note(by, 40), nowMs));
            while (uses.size() > MAX_INCIDENTS) uses.remove(0);
            Fix n = new Fix(f.id, f.text, f.tellPlayers, f.targets, uses);
            fixes.set(i, n);
            save();
            return n;
        }
        throw new Refused("That fix no longer exists.");
    }

    /**
     * Staff edit a fix from the Fixes tab: new text, whether players are told, and which of its existing targets it keeps
     * (targets can only be removed here; at least one must stay). Its count and history are kept.
     */
    public synchronized Fix edit(String id, String text, boolean tellPlayers, Collection<String> keepTargets) {
        String t = Text.note(text == null ? "" : text, MAX_TEXT).replace('\n', ' ').replace("\u00a7", "");
        if (t.isBlank()) throw new Refused("The fix text cannot be empty.");
        for (int i = 0; i < fixes.size(); i++) {
            Fix f = fixes.get(i);
            if (!f.id.equals(id)) continue;
            for (Fix o : fixes) if (o != f && norm(o.text).equals(norm(t))) throw new Refused("Another fix already has this text. Delete one of them instead.");
            Set<String> tg = new LinkedHashSet<>();
            for (String k : f.targets) if (keepTargets.contains(k)) tg.add(k);
            if (tg.isEmpty()) throw new Refused("Keep at least one finding or mod for this fix.");
            Fix n = new Fix(f.id, t, tellPlayers, tg, f.uses);
            fixes.set(i, n);
            save();
            return n;
        }
        throw new Refused("That fix no longer exists.");
    }

    public synchronized void remove(String id) {
        if (!fixes.removeIf(f -> f.id.equals(id))) throw new Refused("That fix no longer exists.");
        save();
    }

    /** Every fix, most used first. */
    public synchronized List<Fix> all() {
        return fixes.stream().sorted(Comparator.comparingInt(Fix::count).reversed().thenComparing(f -> -f.last().atMs)).toList();
    }

    /** Fixes that share at least one target, most used first. */
    public synchronized List<Fix> forTargets(Collection<String> targets) {
        Set<String> want = new LinkedHashSet<>(targets);
        return fixes.stream().filter(f -> f.targets.stream().anyMatch(want::contains))
                .sorted(Comparator.comparingInt(Fix::count).reversed().thenComparing(f -> -f.last().atMs)).toList();
    }

    /** How many times fixes were recorded or confirmed since this time (for the digest). */
    public synchronized int usesSince(long fromMs) {
        int n = 0;
        for (Fix f : fixes) for (Use u : f.uses) if (u.atMs >= fromMs) n++;
        return n;
    }

    /** True the first time this incident is passed in; afterwards false. */
    public synchronized boolean markNotified(String incident) {
        if (notified.contains(incident)) return false;
        notified.add(incident);
        while (notified.size() > MAX_NOTIFIED) notified.remove(notified.iterator().next());
        save();
        return true;
    }

    public synchronized boolean wasNotified(String incident) { return notified.contains(incident); }

    public static JsonObject json(Fix f) {
        JsonObject o = new JsonObject();
        o.addProperty("id", f.id); o.addProperty("text", f.text); o.addProperty("tellPlayers", f.tellPlayers);
        JsonArray tg = new JsonArray(); f.targets.forEach(tg::add); o.add("targets", tg);
        JsonArray us = new JsonArray();
        for (Use u : f.uses) { JsonObject x = new JsonObject(); x.addProperty("incident", u.incident); x.addProperty("by", u.by); x.addProperty("atMs", u.atMs); us.add(x); }
        o.add("uses", us);
        return o;
    }

    // ---------------------------------------------------------------- persistence

    private void load() {
        try {
            if (!Files.isRegularFile(file) || Files.size(file) > 2_000_000) return;
            if (!(JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)) instanceof JsonObject root)) return;
            if (root.get("fixes") instanceof JsonArray a) {
                for (JsonElement e : a) {
                    if (!(e instanceof JsonObject o) || fixes.size() >= MAX_FIXES) continue;
                    try {
                        Set<String> tg = new LinkedHashSet<>();
                        for (JsonElement t : o.getAsJsonArray("targets")) if (TARGET.matcher(t.getAsString()).matches()) tg.add(t.getAsString());
                        List<Use> uses = new ArrayList<>();
                        for (JsonElement u : o.getAsJsonArray("uses")) {
                            JsonObject x = u.getAsJsonObject();
                            uses.add(new Use(x.get("incident").getAsString(), Text.note(x.get("by").getAsString(), 40), x.get("atMs").getAsLong()));
                        }
                        if (tg.isEmpty() || uses.isEmpty()) continue;
                        fixes.add(new Fix(o.get("id").getAsString(), Text.note(o.get("text").getAsString(), MAX_TEXT), o.get("tellPlayers").getAsBoolean(), tg, uses));
                    } catch (RuntimeException ignored) { }
                }
            }
            if (root.get("notified") instanceof JsonArray n) for (JsonElement e : n) if (notified.size() < MAX_NOTIFIED && e.isJsonPrimitive()) notified.add(e.getAsString());
        } catch (IOException | RuntimeException ex) {
            warn.accept("fixes.json could not be read, starting empty: " + ex.getMessage());
        }
    }

    private void save() {
        JsonObject root = new JsonObject();
        JsonArray a = new JsonArray();
        for (Fix f : fixes) a.add(json(f));
        root.add("fixes", a);
        JsonArray n = new JsonArray(); notified.forEach(n::add); root.add("notified", n);
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, GSON.toJson(root) + "\n", StandardCharsets.UTF_8);
            try { Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException e) { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING); }
        } catch (IOException e) {
            throw new Refused("Could not save fixes.json (disk problem; see the server log).");
        }
    }
}
