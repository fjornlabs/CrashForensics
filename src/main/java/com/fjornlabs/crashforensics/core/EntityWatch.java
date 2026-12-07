package com.fjornlabs.crashforensics.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.*;

/**
 * Entity build-up: fed the entity count per dimension and type every 5 minutes, it reports a type that keeps growing
 * (a farm nobody empties, items piling up, villagers breeding without end) before it turns into lag:
 * <ul>
 *   <li>growing: at least 200 of the type now, more than an hour ago by half and by 150, and it went up in at least
 *       9 of the last 12 counts;</li>
 *   <li>very many: 3000 or more of one type in one dimension (2000 for dropped items and experience orbs).</li>
 * </ul>
 * One report per dimension and type per 6 hours. 
 */
public final class EntityWatch {
    public static final long EVERY_MS = 5 * 60_000L;
    private static final int KEEP = 13, MAX_KEYS = 300, MIN_GROWING = 200, VERY_MANY = 3000, VERY_MANY_LOOSE = 2000;
    private static final long COOLDOWN_MS = 6 * 3_600_000L;

    /**
     * One count: "dimension|type" -> number.
     */
    public record Count(long t, Map<String, Integer> perKey) {
    }

    private final Deque<Count> counts = new ArrayDeque<>();
    private final Map<String, Long> lastFired = new HashMap<>();

    /**
     * @return the health event (kind "entities"), or null. The caller adds where the entities are (see {@link #key}).
     */
    public JsonObject check(Count now) {
        Map<String, Integer> top = new HashMap<>();
        now.perKey.entrySet().stream().sorted((a, b) -> Integer.compare(b.getValue(), a.getValue())).limit(MAX_KEYS).forEach(e -> top.put(e.getKey(), e.getValue()));
        counts.addLast(new Count(now.t, top));
        while (counts.size() > KEEP) counts.removeFirst();
        List<Count> list = new ArrayList<>(counts);
        Count first = list.get(0);
        JsonObject best = null;
        int bestScore = 0;
        for (Map.Entry<String, Integer> e : top.entrySet()) {
            String k = e.getKey();
            int n = e.getValue();
            String type = k.substring(k.indexOf('|') + 1);
            boolean loose = type.equals("minecraft:item") || type.equals("minecraft:experience_orb");
            int limit = loose ? VERY_MANY_LOOSE : VERY_MANY;
            String why = null;
            if (n >= limit) {
                why = String.format(Locale.ROOT, "There are %d %s in %s. That many of one kind of entity slows every tick down, and it usually keeps growing.", n, nice(type), dimName(k));
            } else if (list.size() >= KEEP && n >= MIN_GROWING) {
                int then = first.perKey.getOrDefault(k, 0);
                int ups = 0;
                for (int i = 1; i < list.size(); i++)
                    if (list.get(i).perKey.getOrDefault(k, 0) > list.get(i - 1).perKey.getOrDefault(k, 0)) ups++;
                if (n >= then * 1.5 && n - then >= 150 && ups >= 9)
                    why = String.format(Locale.ROOT, "The number of %s in %s went up in %d of the last 12 counts (every 5 minutes): from %d an hour ago to %d now. Something is producing them faster than they go away.", nice(type), dimName(k), ups, then, n);
            }
            if (why == null) continue;
            Long last = lastFired.get(k);
            if (last != null && now.t - last < COOLDOWN_MS) continue;
            if (n > bestScore) {
                bestScore = n;
                best = new JsonObject();
                best.addProperty("kind", "entities");
                best.addProperty("title", n >= limit ? "Very many " + nice(type) : nice(type).substring(0, 1).toUpperCase(Locale.ROOT) + nice(type).substring(1) + " keep piling up");
                best.addProperty("explanation", why + (loose
                        ? " Dropped items pile up from farms whose output is not collected, broken hoppers or mob grinders. They disappear after 5 minutes only while their chunk is loaded."
                        : " Look at the places listed below: usually a farm, a breeder, a spawner or a mod machine that produces them."));
                best.addProperty("value", n + " " + nice(type));
                best.addProperty("normal", first.perKey.getOrDefault(k, 0) + " an hour ago");
                best.addProperty("key", k);
                JsonArray series = new JsonArray();
                for (Count c : list) {
                    JsonArray r = new JsonArray();
                    r.add(c.t);
                    r.add(c.perKey.getOrDefault(k, 0));
                    series.add(r);
                }
                best.add("entitySeries", series);   // [time, count], every 5 minutes, up to an hour
            }
        }
        if (best != null) lastFired.put(best.get("key").getAsString(), now.t);
        return best;
    }

    public static String key(String dim, String type) {
        return dim + "|" + type;
    }

    /**
     * "minecraft:item" -> "dropped items", "minecraft:zombie_villager" -> "zombie villager entities".
     */
    static String nice(String type) {
        if (type.equals("minecraft:item")) return "dropped items";
        if (type.equals("minecraft:experience_orb")) return "experience orbs";
        String n = type.substring(type.indexOf(':') + 1).replace('_', ' ');
        boolean same = n.endsWith("s") || n.endsWith("sh") || n.equals("sheep") || n.equals("cod") || n.equals("salmon");
        return n + (same ? "" : "s") + (type.startsWith("minecraft:") ? "" : " (" + type.substring(0, Math.max(0, type.indexOf(':'))) + ")");
    }

    private static String dimName(String key) {
        String d = key.substring(0, key.indexOf('|'));
        return switch (d) {
            case "minecraft:overworld" -> "the Overworld";
            case "minecraft:the_nether" -> "the Nether";
            case "minecraft:the_end" -> "the End";
            default -> d;
        };
    }
}
