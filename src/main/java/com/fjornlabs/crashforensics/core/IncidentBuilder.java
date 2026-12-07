package com.fjornlabs.crashforensics.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.time.Instant;
import java.util.List;
import java.util.Locale;

/**
 * Assembles the incident JSON from already-collected plain data. No IP addresses are ever written.
 */
public final class IncidentBuilder {
    public static final int SCHEMA = 1;

    private IncidentBuilder() {
    }

    /**
     * @param snap          trail snapshot, or null (config-phase disconnects have none)
     * @param blockEntities census result, or null
     */
    public static JsonObject build(String id, DisconnectFeed.Pending p, PlayerTrail.Snapshot snap,
                                   JsonObject blockEntities, double msptAvg, int playersOnline) {
        DisconnectParser.Disconnect d = p.disconnect();
        long at = p.wallMs();

        JsonObject o = new JsonObject();
        o.addProperty("schema", SCHEMA);
        o.addProperty("id", id);
        o.addProperty("time", Instant.ofEpochMilli(at).toString());

        JsonObject player = new JsonObject();
        player.addProperty("name", Redactor.clean(d.name() != null ? d.name() : "unknown", 32));
        player.addProperty("uuid", d.uuid() != null ? d.uuid() : (snap != null ? snap.uuid() : null));
        o.add("player", player);

        o.addProperty("phase", d.phase().name().toLowerCase(Locale.ROOT));
        o.addProperty("reason", Redactor.clean(d.reason(), 400));
        o.addProperty("category", p.category().key());
        o.addProperty("ambiguous", p.category() == ReasonFilter.Category.TIMEOUT || p.category() == ReasonFilter.Category.ABRUPT);

        JsonObject server = new JsonObject();
        server.addProperty("msptAvg", round1(msptAvg));
        server.addProperty("playersOnline", playersOnline);
        o.add("server", server);

        JsonArray errs = new JsonArray();
        for (RecentLog.Entry e : p.nearbyErrors()) {
            JsonObject j = new JsonObject();
            j.addProperty("agoMs", at - e.wallMs());
            j.addProperty("text", e.text());
            errs.add(j);
        }
        o.add("nearbyNetworkErrors", errs); // not attributed to a player; the log does not say whose connection it was

        addTrail(o, snap, at);
        if (blockEntities != null) o.add("blockEntities", blockEntities);

        JsonArray notes = new JsonArray();
        if (p.category() == ReasonFilter.Category.TIMEOUT) {
            notes.add("'Timed out' can be a client crash, a network drop, or a server stall. Compare server.msptAvg and the log's \"Can't keep up\" lines around this time.");
        }
        if (p.category() == ReasonFilter.Category.ABRUPT) {
            notes.add("Logged as 'Disconnected', but a connection error was logged just before it. The client process died, was killed, or lost its network. A normal quit produces no such error. Check the client's crash report or latest.log.");
        }
        if (snap == null && d.phase() == DisconnectParser.Phase.PLAY) {
            notes.add("No trail found for this player (joined before the mod started, or already purged).");
        }
        o.add("notes", notes);
        return o;
    }

    /**
     * The player's recent positions and the chunks sent to them, their session length and last known spot (if there is a trail).
     */
    public static void addTrail(JsonObject o, PlayerTrail.Snapshot snap, long at) {
        if (snap != null) {
            o.addProperty("sessionMs", Math.max(0, at - snap.joinedMs()));
            JsonObject trail = new JsonObject();
            JsonArray pos = new JsonArray();
            for (PlayerTrail.PosSample s : snap.positions()) {
                JsonObject j = new JsonObject();
                j.addProperty("agoMs", at - s.wallMs());
                j.addProperty("dim", s.dim());
                j.addProperty("x", round1(s.x()));
                j.addProperty("y", round1(s.y()));
                j.addProperty("z", round1(s.z()));
                pos.add(j);
            }
            trail.add("positions", pos);
            JsonArray ch = new JsonArray();
            for (PlayerTrail.ChunkSample s : snap.chunks()) {
                JsonObject j = new JsonObject();
                j.addProperty("agoMs", at - s.wallMs());
                j.addProperty("dim", s.dim());
                j.addProperty("cx", s.cx());
                j.addProperty("cz", s.cz());
                ch.add(j);
            }
            trail.add("chunksSent", ch);
            JsonArray acts = new JsonArray();
            for (PlayerTrail.Action a : snap.actions()) {
                if (a.wallMs() > at) continue;   // after the incident
                JsonObject j = new JsonObject();
                j.addProperty("agoMs", at - a.wallMs());
                if (a.count() > 1) {
                    j.addProperty("count", a.count());
                    j.addProperty("spanMs", a.wallMs() - a.firstMs());
                }
                j.addProperty("text", a.text());
                acts.add(j);
            }
            if (!acts.isEmpty()) trail.add("actions", acts);
            o.add("trail", trail);

            List<PlayerTrail.PosSample> ps = snap.positions();
            if (!ps.isEmpty()) {
                PlayerTrail.PosSample last = ps.get(ps.size() - 1);
                JsonObject lk = new JsonObject();
                lk.addProperty("dim", last.dim());
                lk.addProperty("x", round1(last.x()));
                lk.addProperty("y", round1(last.y()));
                lk.addProperty("z", round1(last.z()));
                lk.addProperty("chunkX", ((int) Math.floor(last.x())) >> 4);
                lk.addProperty("chunkZ", ((int) Math.floor(last.z())) >> 4);
                lk.addProperty("ageMs", at - last.wallMs());
                o.add("lastKnown", lk);
            }
        }
    }

    /**
     * A bug report a player sent (/bugreport or the in-game window): what they wrote, where they stood, their trail and the
     * block entities around them, like a disconnect incident; category "report", never counted as a crash.
     */
    public static JsonObject buildReport(String id, String name, String uuid, String text, PlayerTrail.Snapshot snap, JsonObject blockEntities,
                                         double msptAvg, int playersOnline, long at, String dim, double x, double y, double z) {
        JsonObject o = new JsonObject();
        o.addProperty("schema", SCHEMA);
        o.addProperty("id", id);
        o.addProperty("time", Instant.ofEpochMilli(at).toString());
        JsonObject player = new JsonObject();
        player.addProperty("name", Redactor.clean(name, 32));
        if (uuid != null) player.addProperty("uuid", uuid);
        o.add("player", player);
        o.addProperty("phase", "report");
        o.addProperty("category", "report");
        String clean = Redactor.clean(text == null ? "" : text.replaceAll("\u00a7.?", "").strip(), 1000);   // no colour codes
        o.addProperty("reason", clean.isEmpty() ? "(no description)" : clean);
        o.addProperty("ambiguous", false);
        JsonObject server = new JsonObject();
        server.addProperty("msptAvg", round1(msptAvg));
        server.addProperty("playersOnline", playersOnline);
        o.add("server", server);
        if (dim != null) {
            JsonObject where = new JsonObject();
            where.addProperty("dim", dim);
            where.addProperty("x", round1(x));
            where.addProperty("y", round1(y));
            where.addProperty("z", round1(z));
            where.addProperty("chunkX", ((int) Math.floor(x)) >> 4);
            where.addProperty("chunkZ", ((int) Math.floor(z)) >> 4);
            o.add("reportedAt", where);
        }
        addTrail(o, snap, at);
        if (blockEntities != null) o.add("blockEntities", blockEntities);
        o.add("notes", new JsonArray());
        return o;
    }

    private static double round1(double v) {
        return Math.round(v * 10.0) / 10.0;
    }
}
