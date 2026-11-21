package com.fjornlabs.crashforensics.mc;

import com.fjornlabs.crashforensics.core.ForensicsConfig;
import com.fjornlabs.crashforensics.core.PlayerTrail;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.chunk.LevelChunk;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;

/**
 * Counts block entity types in the chunks around where the player last was. SERVER THREAD ONLY.
 * Never loads or generates chunks: unloaded chunks are skipped and counted.
 */
public final class BlockEntityCensus {
    private static final int MAX_BE_PER_CHUNK = 5_000;
    private static final int MAX_TYPES = 30;
    private static final int MAX_CHUNK_ROWS = 32;

    private BlockEntityCensus() {}

    public static JsonObject run(MinecraftServer server, PlayerTrail.Snapshot snap, ForensicsConfig cfg) {
        PlayerTrail.PosSample lp = snap.positions().isEmpty() ? null : snap.positions().get(snap.positions().size() - 1);
        PlayerTrail.ChunkSample lc = snap.chunks().isEmpty() ? null : snap.chunks().get(snap.chunks().size() - 1);
        if (lp == null && lc == null) return null;

        String dim;
        if (lp != null && (lc == null || lp.wallMs() >= lc.wallMs())) dim = lp.dim();
        else dim = lc.dim();

        ServerLevel level;
        try {
            ResourceKey<Level> key = ResourceKey.create(Registries.DIMENSION, ResourceLocation.parse(dim));
            level = server.getLevel(key);
        } catch (RuntimeException e) {
            level = null;
        }
        JsonObject out = new JsonObject();
        out.addProperty("dimension", dim);
        if (level == null) {
            out.addProperty("error", "dimension not loaded");
            return out;
        }

        LinkedHashSet<Long> wanted = new LinkedHashSet<>();
        if (lp != null && lp.dim().equals(dim)) {
            int pcx = ((int) Math.floor(lp.x())) >> 4;
            int pcz = ((int) Math.floor(lp.z())) >> 4;
            int r = cfg.censusRadiusChunks;
            for (int dx = -r; dx <= r; dx++) {
                for (int dz = -r; dz <= r; dz++) wanted.add(ChunkPos.asLong(pcx + dx, pcz + dz));
            }
        }
        List<PlayerTrail.ChunkSample> sent = snap.chunks();
        int taken = 0;
        for (int i = sent.size() - 1; i >= 0 && taken < cfg.censusRecentChunks; i--) {
            PlayerTrail.ChunkSample s = sent.get(i);
            if (s.dim().equals(dim)) {
                wanted.add(ChunkPos.asLong(s.cx(), s.cz()));
                taken++;
            }
        }

        Map<String, Integer> totals = new HashMap<>();
        List<JsonObject> rows = new ArrayList<>();
        int sampled = 0;
        int loaded = 0;
        int totalBe = 0;
        for (long packed : wanted) {
            if (sampled >= cfg.censusMaxChunks) break;
            sampled++;
            int cx = ChunkPos.getX(packed);
            int cz = ChunkPos.getZ(packed);
            LevelChunk chunk = level.getChunkSource().getChunkNow(cx, cz); // returns null if not loaded; does not load
            if (chunk == null) continue;
            loaded++;
            Map<String, Integer> local = new HashMap<>();
            int n = 0;
            for (BlockEntity be : chunk.getBlockEntities().values()) {
                if (++n > MAX_BE_PER_CHUNK) break;
                ResourceLocation id = BuiltInRegistries.BLOCK_ENTITY_TYPE.getKey(be.getType());
                String type = id == null ? "unknown" : id.toString();
                local.merge(type, 1, Integer::sum);
                totals.merge(type, 1, Integer::sum);
            }
            int chunkTotal = Math.min(n, MAX_BE_PER_CHUNK);
            totalBe += chunkTotal;
            if (chunkTotal > 0) {
                JsonObject row = new JsonObject();
                row.addProperty("cx", cx);
                row.addProperty("cz", cz);
                row.addProperty("total", chunkTotal);
                row.add("types", topTypes(local, MAX_TYPES));
                rows.add(row);
            }
        }
        rows.sort((a, b) -> Integer.compare(b.get("total").getAsInt(), a.get("total").getAsInt()));

        out.addProperty("chunksSampled", sampled);
        out.addProperty("chunksLoaded", loaded);
        out.addProperty("totalBlockEntities", totalBe);
        out.add("types", topTypesArray(totals, MAX_TYPES));
        JsonArray chunkRows = new JsonArray();
        for (int i = 0; i < Math.min(rows.size(), MAX_CHUNK_ROWS); i++) chunkRows.add(rows.get(i));
        out.add("chunks", chunkRows);
        return out;
    }

    private static JsonObject topTypes(Map<String, Integer> m, int max) {
        JsonObject o = new JsonObject();
        m.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .limit(max)
                .forEach(e -> o.addProperty(e.getKey(), e.getValue()));
        return o;
    }

    private static JsonArray topTypesArray(Map<String, Integer> m, int max) {
        JsonArray a = new JsonArray();
        m.entrySet().stream()
                .sorted((x, y) -> Integer.compare(y.getValue(), x.getValue()))
                .limit(max)
                .forEach(e -> {
                    JsonObject j = new JsonObject();
                    j.addProperty("type", e.getKey());
                    j.addProperty("count", e.getValue());
                    a.add(j);
                });
        return a;
    }
}
