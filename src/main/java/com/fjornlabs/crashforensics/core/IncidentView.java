package com.fjornlabs.crashforensics.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Read-only, defensively parsed view of one incident file (schema 1). Incident files are on disk where
 * staff can edit them, so every field is validated, bounded and optional.
 */
public record IncidentView(String id, long timeMs, String name, String uuid, String phase, String category,
                           long sessionMs, String lastDim, int lastCx, int lastCz,
                           List<ChunkSent> chunksSent, String censusDim,
                           List<CensusChunk> censusChunks, Map<String, Integer> censusTypes) {

    public record ChunkSent(long agoMs, String dim, int cx, int cz) {
    }

    public record CensusChunk(int cx, int cz, Map<String, Integer> types) {
    }

    private static final int MAX_CHUNKS_SENT = 512;
    private static final int MAX_CENSUS_CHUNKS = 256;
    private static final int MAX_TYPES = 64;

    public String playerKey() {
        return uuid != null ? uuid : "name:" + name;
    }

    /**
     * Returns null if the object is not a usable schema-1 incident.
     */
    public static IncidentView parse(String id, JsonObject o) {
        try {
            if (lng(o, "schema", -1) != 1) return null;
            long t = Instant.parse(str(o, "time")).toEpochMilli();
            JsonObject pl = obj(o, "player");
            String name = Redactor.clean(str(pl, "name"), 32);
            String uuid = str(pl, "uuid");
            if (uuid != null) uuid = Redactor.clean(uuid, 40);
            String phase = str(o, "phase");
            String cat = str(o, "category");
            long session = lng(o, "sessionMs", 0);

            String lastDim = null;
            int lcx = 0, lcz = 0;
            JsonObject lk = obj(o, "lastKnown");
            if (lk != null && str(lk, "dim") != null) {
                lastDim = Redactor.clean(str(lk, "dim"), 80);
                lcx = (int) lng(lk, "chunkX", 0);
                lcz = (int) lng(lk, "chunkZ", 0);
            }

            List<ChunkSent> sent = new ArrayList<>();
            JsonObject trail = obj(o, "trail");
            if (trail != null && trail.get("chunksSent") instanceof JsonArray arr) {
                for (JsonElement e : arr) {
                    if (sent.size() >= MAX_CHUNKS_SENT) break;
                    if (!e.isJsonObject()) continue;
                    JsonObject j = e.getAsJsonObject();
                    String dim = str(j, "dim");
                    if (dim == null) continue;
                    sent.add(new ChunkSent(lng(j, "agoMs", 0), Redactor.clean(dim, 80), (int) lng(j, "cx", 0), (int) lng(j, "cz", 0)));
                }
            }

            String cDim = null;
            List<CensusChunk> rows = new ArrayList<>();
            Map<String, Integer> types = new LinkedHashMap<>();
            JsonObject be = obj(o, "blockEntities");
            if (be != null) {
                cDim = str(be, "dimension");
                if (be.get("types") instanceof JsonArray ta) {
                    for (JsonElement e : ta) {
                        if (types.size() >= MAX_TYPES || !e.isJsonObject()) continue;
                        String ty = str(e.getAsJsonObject(), "type");
                        if (ty != null) types.put(Redactor.clean(ty, 80), (int) lng(e.getAsJsonObject(), "count", 1));
                    }
                }
                if (be.get("chunks") instanceof JsonArray ca) {
                    for (JsonElement e : ca) {
                        if (rows.size() >= MAX_CENSUS_CHUNKS || !e.isJsonObject()) continue;
                        JsonObject j = e.getAsJsonObject();
                        Map<String, Integer> m = new LinkedHashMap<>();
                        JsonObject tj = obj(j, "types");
                        if (tj != null) {
                            for (Map.Entry<String, JsonElement> en : tj.entrySet()) {
                                if (m.size() >= MAX_TYPES) break;
                                if (en.getValue().isJsonPrimitive())
                                    m.put(Redactor.clean(en.getKey(), 80), en.getValue().getAsInt());
                            }
                        }
                        rows.add(new CensusChunk((int) lng(j, "cx", 0), (int) lng(j, "cz", 0), m));
                    }
                }
            }
            return new IncidentView(id, t, name, uuid, phase == null ? "" : phase, cat == null ? "" : cat,
                    session, lastDim, lcx, lcz, sent, cDim == null ? null : Redactor.clean(cDim, 80), rows, types);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String str(JsonObject o, String k) {
        if (o == null) return null;
        JsonElement e = o.get(k);
        return e != null && e.isJsonPrimitive() ? e.getAsString() : null;
    }

    private static long lng(JsonObject o, String k, long d) {
        if (o == null) return d;
        JsonElement e = o.get(k);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber() ? e.getAsLong() : d;
    }

    private static JsonObject obj(JsonObject o, String k) {
        if (o == null) return null;
        JsonElement e = o.get(k);
        return e != null && e.isJsonObject() ? e.getAsJsonObject() : null;
    }
}
