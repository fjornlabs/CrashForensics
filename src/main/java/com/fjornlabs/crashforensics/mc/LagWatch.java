package com.fjornlabs.crashforensics.mc;

import com.fjornlabs.crashforensics.core.ForensicsConfig;
import com.fjornlabs.crashforensics.core.PlayerTrail;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.AABB;

import java.time.Instant;
import java.util.*;
import java.util.function.Function;

/**
 * Lag spike capture. SERVER THREAD ONLY. Once a second the tick time (Minecraft's own average over the last 100 ticks) is
 * checked; if it stays at or above lag.msptThreshold for lag.seconds, one "lag" incident is built: every online player's
 * position with the block entities and entities around them, and per dimension the entity count and most common entity
 * types. Then nothing for lag.cooldownMinutes. Reads only loaded chunks and loaded entities; bounded.
 */
public final class LagWatch {
    private static final int MAX_PLAYERS = 20, MAX_ENTITIES_SCANNED = 100_000, TOP = 10;

    private long lagSinceMs;
    private long lastCaptureMs;

    /**
     * When the last lag capture was recorded (0 = none yet).
     */
    public long lastCaptureMs() {
        return lastCaptureMs;
    }

    /**
     * The capture part only (players' surroundings, entities per dimension), for other incidents such as a TPS drop.
     */
    public static JsonObject captureOnly(MinecraftServer server, ForensicsConfig cfg, Function<UUID, PlayerTrail> trails, long nowMs, long lastedMs) {
        try {
            double mspt = server.getAverageTickTimeNanos() / 1_000_000.0;
            return capture(server, cfg, trails, nowMs, mspt, lastedMs).getAsJsonObject("lag");
        } catch (RuntimeException e) {
            return null;
        }
    }

    /**
     * @return the incident to record, or null.
     */
    public JsonObject check(MinecraftServer server, ForensicsConfig cfg, Function<UUID, PlayerTrail> trails, long nowMs) {
        if (!cfg.lagCapture) {
            lagSinceMs = 0;
            return null;
        }
        double mspt = server.getAverageTickTimeNanos() / 1_000_000.0;
        if (mspt < cfg.lagMsptThreshold) {
            lagSinceMs = 0;
            return null;
        }
        if (lagSinceMs == 0) lagSinceMs = nowMs;
        if (nowMs - lagSinceMs < cfg.lagSeconds * 1000L) return null;
        if (lastCaptureMs > 0 && nowMs - lastCaptureMs < cfg.lagCooldownMinutes * 60_000L) return null;
        lastCaptureMs = nowMs;
        long lastedMs = nowMs - lagSinceMs;
        try {
            return capture(server, cfg, trails, nowMs, mspt, lastedMs);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static JsonObject capture(MinecraftServer server, ForensicsConfig cfg, Function<UUID, PlayerTrail> trails, long nowMs, double mspt, long lastedMs) {
        JsonObject lag = new JsonObject();
        lag.addProperty("msptAvg", Math.round(mspt * 10) / 10.0);
        lag.addProperty("tps", Math.round(Math.min(20, 1000 / Math.max(mspt, 1)) * 10) / 10.0);
        lag.addProperty("lastedMs", lastedMs);
        JsonArray players = new JsonArray();
        JsonArray names = new JsonArray();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            names.add(p.getGameProfile().getName());
            if (players.size() >= MAX_PLAYERS) continue;
            JsonObject o = new JsonObject();
            o.addProperty("name", p.getGameProfile().getName());
            o.addProperty("dim", p.level().dimension().location().toString());
            o.addProperty("x", (int) Math.floor(p.getX()));
            o.addProperty("y", (int) Math.floor(p.getY()));
            o.addProperty("z", (int) Math.floor(p.getZ()));
            o.addProperty("cx", p.chunkPosition().x);
            o.addProperty("cz", p.chunkPosition().z);
            PlayerTrail t = trails.apply(p.getUUID());
            if (t != null) {
                JsonObject census = BlockEntityCensus.run(server, t.snapshot(), cfg);
                if (census != null) o.add("blockEntities", census);
            }
            int r = Math.max(1, cfg.censusRadiusChunks) * 16;
            List<Entity> near = p.serverLevel().getEntities((Entity) null, new AABB(p.getX() - r, p.getY() - 128, p.getZ() - r, p.getX() + r, p.getY() + 128, p.getZ() + r), e -> true);
            o.add("entitiesNear", counts(near, near.size()));
            players.add(o);
        }
        lag.add("players", players);
        JsonArray dims = new JsonArray();
        int scanned = 0;
        for (ServerLevel level : server.getAllLevels()) {
            Map<String, Integer> byType = new HashMap<>();
            int total = 0;
            for (Entity e : level.getAllEntities()) {
                if (scanned++ >= MAX_ENTITIES_SCANNED) break;
                total++;
                byType.merge(typeOf(e), 1, Integer::sum);
            }
            if (total == 0) continue;
            JsonObject d = new JsonObject();
            d.addProperty("dim", level.dimension().location().toString());
            d.addProperty("entities", total);
            d.add("types", top(byType));
            dims.add(d);
        }
        lag.add("dimensions", dims);

        JsonObject o = new JsonObject();
        o.addProperty("schema", 1);
        o.addProperty("time", Instant.ofEpochMilli(nowMs).toString());
        o.add("player", new JsonObject());
        o.addProperty("phase", "lag");
        o.addProperty("category", "lag");
        o.addProperty("reason", String.format(Locale.ROOT, "The server lagged: %.0f ms per tick (about %.1f TPS) for %d seconds.", mspt, Math.min(20, 1000 / Math.max(mspt, 1)), lastedMs / 1000));
        o.addProperty("ambiguous", false);
        JsonObject srv = new JsonObject();
        srv.addProperty("msptAvg", Math.round(mspt * 10) / 10.0);
        srv.addProperty("playersOnline", names.size());
        o.add("server", srv);
        o.add("playersOnline", names);
        o.add("lag", lag);
        JsonArray notes = new JsonArray();
        notes.add("Captured while the server was lagging. The busiest block entities and entities are the first things to check.");
        o.add("notes", notes);
        return o;
    }

    private static JsonObject counts(List<Entity> list, int total) {
        Map<String, Integer> byType = new HashMap<>();
        int n = 0;
        for (Entity e : list) {
            if (n++ >= 20_000) break;
            byType.merge(typeOf(e), 1, Integer::sum);
        }
        JsonObject o = new JsonObject();
        o.addProperty("total", total);
        o.add("types", top(byType));
        return o;
    }

    static String typeOf(Entity e) {
        ResourceLocation id = BuiltInRegistries.ENTITY_TYPE.getKey(e.getType());
        return id == null ? "unknown" : id.toString();
    }

    private static JsonArray top(Map<String, Integer> m) {
        JsonArray a = new JsonArray();
        m.entrySet().stream().sorted((x, y) -> Integer.compare(y.getValue(), x.getValue())).limit(TOP).forEach(e -> {
            JsonObject j = new JsonObject();
            j.addProperty("type", e.getKey());
            j.addProperty("count", e.getValue());
            a.add(j);
        });
        return a;
    }
}
