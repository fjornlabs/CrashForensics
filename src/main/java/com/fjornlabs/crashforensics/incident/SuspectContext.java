package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.IncidentView;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** "Shared with other players": which of this incident's last chunks are also suspect chunks in the ranking. */
public final class SuspectContext {
    private SuspectContext() {}

    public static String dimName(String d) {
        if (d == null) return "";
        return switch (d) {
            case "minecraft:overworld" -> "Overworld";
            case "minecraft:the_nether" -> "Nether";
            case "minecraft:the_end" -> "End";
            default -> d;
        };
    }

    /** Up to 5 plain-language lines, best score first. Empty if nothing matches (or there is no ranking yet). */
    public static List<String> forIncident(IncidentView v, JsonObject suspects) {
        List<String> out = new ArrayList<>();
        if (v == null || suspects == null || !(suspects.get("chunkPeaks") instanceof JsonArray peaks)) return out;
        Set<String> mine = new HashSet<>();
        for (IncidentView.ChunkSent c : v.chunksSent()) mine.add(c.dim() + "|" + c.cx() + "|" + c.cz());
        record Hit(double score, String line) {}
        List<Hit> hits = new ArrayList<>();
        for (JsonElement e : peaks) {
            try {
                if (!e.isJsonObject()) continue;
                JsonObject p = e.getAsJsonObject();
                String dim = p.get("dim").getAsString();
                int cx = p.get("cx").getAsInt(), cz = p.get("cz").getAsInt();
                if (!mine.contains(dim + "|" + cx + "|" + cz)) continue;
                int players = p.get("players").getAsInt();
                int incidents = p.get("incidents").getAsInt();
                double score = p.get("score").getAsDouble();
                StringBuilder b = new StringBuilder("Chunk ").append(cx).append(", ").append(cz).append(" (").append(dimName(dim)).append(") was among the last chunks of ")
                        .append(players).append(" different player").append(players == 1 ? "" : "s").append(" (").append(incidents).append(" incident").append(incidents == 1 ? "" : "s")
                        .append(", score ").append(score).append(").");
                if (p.has("popularArea") && p.get("popularArea").getAsBoolean()) b.append(" This is a busy area, so it may be a coincidence.");
                hits.add(new Hit(score, b.toString()));
            } catch (RuntimeException ignored) { }
        }
        hits.sort(Comparator.comparingDouble(Hit::score).reversed());
        for (int i = 0; i < Math.min(5, hits.size()); i++) out.add(hits.get(i).line());
        return out;
    }
}
