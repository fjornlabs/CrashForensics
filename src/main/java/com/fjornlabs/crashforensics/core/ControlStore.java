package com.fjornlabs.crashforensics.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * Anonymous "control" samples: where a random online player stood and what block entities were around,
 * taken periodically while nothing was wrong. They tell the correlator what is NORMAL (popular areas,
 * ever-present block entity types). One JSON object per line; no names, no UUIDs.
 */
public final class ControlStore {
    private static final int READ_CAP = 5_000;

    private ControlStore() {
    }

    public static JsonObject build(long nowMs, String dim, int cx, int cz, JsonObject census) {
        JsonObject o = new JsonObject();
        o.addProperty("t", nowMs);
        o.addProperty("dim", dim);
        o.addProperty("cx", cx);
        o.addProperty("cz", cz);
        JsonObject types = new JsonObject();
        int loaded = 0;
        if (census != null) {
            if (census.get("chunksLoaded") != null && census.get("chunksLoaded").isJsonPrimitive())
                loaded = census.get("chunksLoaded").getAsInt();
            if (census.get("types") instanceof JsonArray arr) {
                for (JsonElement e : arr) {
                    if (!e.isJsonObject()) continue;
                    JsonObject j = e.getAsJsonObject();
                    if (j.get("type") != null && j.get("count") != null)
                        types.addProperty(j.get("type").getAsString(), j.get("count").getAsInt());
                }
            }
        }
        o.addProperty("chunksLoaded", loaded);
        o.add("types", types);
        return o;
    }

    public static List<JsonObject> readAll(Path file) {
        List<JsonObject> out = new ArrayList<>();
        if (!Files.isRegularFile(file)) return out;
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (out.size() >= READ_CAP) break;
                if (line.isBlank()) continue;
                try {
                    JsonElement e = JsonParser.parseString(line);
                    if (e.isJsonObject()) out.add(e.getAsJsonObject());
                } catch (RuntimeException ignored) {
                    // skip a damaged line, keep the rest
                }
            }
        } catch (IOException ignored) {
            // unreadable file: behave as if there are no controls
        }
        return out;
    }

    /**
     * Appends one line; if the file then exceeds maxLines, rewrites it keeping only the newest lines.
     */
    public static void append(Path file, JsonObject rec, int maxLines) throws IOException {
        Files.createDirectories(file.getParent());
        Files.writeString(file, rec + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        if (lines.size() > maxLines) {
            List<String> keep = lines.subList(lines.size() - maxLines, lines.size());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.write(tmp, keep, StandardCharsets.UTF_8);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
