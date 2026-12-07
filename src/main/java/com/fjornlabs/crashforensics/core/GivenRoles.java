package com.fjornlabs.crashforensics.core;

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
import java.util.UUID;

/**
 * Roles given in the panel (Settings, Access), kept so the panel can list the ones whose player has no panel link yet
 * (they may not even have joined). LuckPerms holds the actual permission; this is only the record. Setting a player
 * back to "auto" removes the entry. Kept in crash-forensics/given-roles.json. Thread-safe.
 */
public final class GivenRoles {
    public record Given(UUID id, String name, String role, String by, long atMs) {
    }

    private static final int MAX = 500;
    private final Path file;
    private final Map<UUID, Given> map = new LinkedHashMap<>();

    public GivenRoles(Path file) {
        this.file = file;
        try {
            if (Files.isRegularFile(file) && Files.size(file) < 500_000) {
                JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
                if (o.has("given")) for (JsonElement e : o.getAsJsonArray("given")) {
                    JsonObject g = e.getAsJsonObject();
                    UUID id = UUID.fromString(g.get("id").getAsString());
                    map.put(id, new Given(id, str(g, "name"), str(g, "role"), str(g, "by"), g.has("atMs") ? g.get("atMs").getAsLong() : 0));
                }
            }
        } catch (IOException | RuntimeException ignored) {
        }
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && !o.get(k).isJsonNull() ? o.get(k).getAsString() : "";
    }

    /** Records a role change; "auto" (back to LuckPerms groups / op level) forgets the player. */
    public synchronized void record(UUID id, String name, String role, String by, long nowMs) {
        if (role.equals("auto")) map.remove(id);
        else {
            Given old = map.remove(id);
            String n = name == null || name.isEmpty() ? (old == null ? "" : old.name()) : name;
            map.put(id, new Given(id, n, role, by == null ? "" : by, nowMs));
            while (map.size() > MAX) map.remove(map.keySet().iterator().next());
        }
        save();
    }

    public synchronized List<Given> all() {
        return new ArrayList<>(map.values());
    }

    private void save() {
        JsonArray a = new JsonArray();
        for (Given g : map.values()) {
            JsonObject j = new JsonObject();
            j.addProperty("id", g.id().toString());
            j.addProperty("name", g.name());
            j.addProperty("role", g.role());
            j.addProperty("by", g.by());
            j.addProperty("atMs", g.atMs());
            a.add(j);
        }
        JsonObject o = new JsonObject();
        o.addProperty("schema", 1);
        o.add("given", a);
        try {
            SuspectsRunner.writeAtomic(file, o + "\n");
        } catch (IOException ignored) {
        }
    }
}
