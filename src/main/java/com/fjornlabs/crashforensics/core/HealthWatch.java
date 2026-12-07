package com.fjornlabs.crashforensics.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.*;

/**
 * Health watch: compares the server with what is normal FOR THIS SERVER (learned from the per-minute stats history)
 * and reports what is clearly out of the ordinary. Fed one point every 10 seconds.
 * <ul>
 *   <li>tps: TPS stays well below its normal level (median minus a few times its usual spread) for tpsDropSeconds;</li>
 *   <li>memory-spike: memory use jumps far above its normal high within 5 minutes;</li>
 *   <li>memory-full: memory never drops below 90% of max for 2 minutes (garbage collection cannot free it: an
 *       out-of-memory crash is near);</li>
 *   <li>memory-climb: the lowest memory use (after garbage collection) rises steadily for hours, typical of a leak.</li>
 * </ul>
 * Relative checks need at least an hour of history. Each kind has a cooldown. Bounded.
 */
public final class HealthWatch {
    /**
     * One 10-second point. memMax 0 = unknown.
     */
    public record Point(long t, double tps, double mspt, int memUsedMb, int memMaxMb, int players) {
    }

    private static final int KEEP_POINTS = 180;                     // 30 minutes of 10-second points
    private static final long BASELINE_EVERY_MS = 10 * 60_000L, CLIMB_COOLDOWN_MS = 6 * 3_600_000L;

    private final Deque<Point> recent = new ArrayDeque<>();
    private final Map<String, Long> lastFired = new HashMap<>();
    private long baselineAt;
    private int baselineSamples;
    private double tpsMedian, tpsSpread, memHighPct;
    private boolean climbing;
    private String climbText = "";

    /**
     * @param history          the per-minute stats (ServerStats), oldest first
     * @param tpsDropSeconds   how long TPS must stay low; @param cooldownMs per kind
     * @param recentLagCapture a lag capture was just recorded (then a TPS drop is not reported twice)
     * @return the event (kind, title, explanation, value, normal, series), or null
     */
    public JsonObject check(Point p, List<ServerStats.Sample> history, int tpsDropSeconds, long cooldownMs, boolean recentLagCapture) {
        recent.addLast(p);
        while (recent.size() > KEEP_POINTS) recent.removeFirst();
        if (p.t - baselineAt >= BASELINE_EVERY_MS) baseline(history, p.t);
        List<Point> pts = new ArrayList<>(recent);

        // memory nearly full: the LOWEST use in the last 2 minutes is still >= 90% of max
        if (p.memMaxMb > 0) {
            List<Point> last2 = since(pts, p.t - 120_000L);
            if (last2.size() >= 12 && pct(minUsed(last2), p.memMaxMb) >= 90 && ready("memory-full", p.t, cooldownMs))
                return event("memory-full", "Memory nearly full",
                        String.format(Locale.ROOT, "For 2 minutes memory never went below %d%% of the %d MB the server may use: garbage collection cannot free it. An out-of-memory crash is likely soon.", pct(minUsed(last2), p.memMaxMb), p.memMaxMb),
                        pct(p.memUsedMb, p.memMaxMb) + "% used", "", pts);
        }
        if (baselineSamples < 60) return null;   // less than an hour of history: no idea yet what is normal

        // TPS drop: below (normal - max(3, 4 x usual spread)) for tpsDropSeconds
        double limit = Math.min(19.0, tpsMedian - Math.max(3.0, 4 * tpsSpread));
        List<Point> lastN = since(pts, p.t - tpsDropSeconds * 1000L);
        if (!recentLagCapture && lastN.size() >= Math.max(3, tpsDropSeconds / 10) && lastN.stream().allMatch(x -> x.tps < limit) && ready("tps", p.t, cooldownMs)) {
            double avg = lastN.stream().mapToDouble(Point::tps).average().orElse(p.tps);
            return event("tps", "TPS dropped",
                    String.format(Locale.ROOT, "TPS stayed around %.1f for %d seconds; normal for this server is %.1f. Something is making the server work much harder than usual.", avg, tpsDropSeconds, tpsMedian),
                    String.format(Locale.ROOT, "%.1f TPS", avg), String.format(Locale.ROOT, "%.1f TPS", tpsMedian), pts);
        }

        // memory spike: far above the normal high, and a jump within 5 minutes
        if (p.memMaxMb > 0) {
            int now = pct(p.memUsedMb, p.memMaxMb), low5 = pct(minUsed(since(pts, p.t - 300_000L)), p.memMaxMb);
            if (now >= Math.max(memHighPct + 20, 60) && now - low5 >= 25 && ready("memory-spike", p.t, cooldownMs))
                return event("memory-spike", "Memory spike",
                        String.format(Locale.ROOT, "Memory use jumped from %d%% to %d%% of max within 5 minutes; it normally stays below about %.0f%%. Something loaded a lot at once (chunks, entities, a big structure, a mod's cache).", low5, now, memHighPct),
                        now + "% used", String.format(Locale.ROOT, "below %.0f%%", memHighPct), pts);
        }

        // memory climbing (from the baseline pass)
        if (climbing && ready("memory-climb", p.t, CLIMB_COOLDOWN_MS)) {
            climbing = false;
            return event("memory-climb", "Memory keeps climbing", climbText, pct(p.memUsedMb, Math.max(1, p.memMaxMb)) + "% used", "", pts);
        }
        return null;
    }

    private boolean ready(String kind, long now, long cooldownMs) {
        Long last = lastFired.get(kind);
        if (last != null && now - last < cooldownMs) return false;
        lastFired.put(kind, now);
        return true;
    }

    /**
     * Normal values from the per-minute history, leaving out the last 15 minutes (the event itself).
     */
    private void baseline(List<ServerStats.Sample> history, long now) {
        baselineAt = now;
        List<ServerStats.Sample> h = new ArrayList<>();
        for (ServerStats.Sample s : history) if (s.t() < now - 15 * 60_000L) h.add(s);
        baselineSamples = h.size();
        if (h.size() < 60) return;
        double[] tps = h.stream().mapToDouble(ServerStats.Sample::tps).sorted().toArray();
        tpsMedian = median(tps);
        double[] dev = Arrays.stream(tps).map(x -> Math.abs(x - tpsMedian)).sorted().toArray();
        tpsSpread = Math.max(0.5, 1.4826 * median(dev));
        double[] mem = h.stream().filter(s -> s.heapMaxMb() > 0).mapToDouble(s -> 100.0 * s.heapUsedMb() / s.heapMaxMb()).sorted().toArray();
        memHighPct = mem.length == 0 ? 100 : mem[(int) Math.min(mem.length - 1, Math.floor(mem.length * 0.9))];
        // leak check: the lowest use per 30-minute block over the last 4 hours rises every block, by >= 20% of max in total
        List<Double> lows = new ArrayList<>();
        for (long from = now - 4 * 3_600_000L; from < now - 15 * 60_000L; from += 30 * 60_000L) {
            final long f = from;
            double low = h.stream().filter(s -> s.t() >= f && s.t() < f + 30 * 60_000L && s.heapMaxMb() > 0)
                    .mapToDouble(s -> 100.0 * s.heapUsedMb() / s.heapMaxMb()).min().orElse(-1);
            if (low >= 0) lows.add(low);
        }
        climbing = false;
        if (lows.size() >= 6) {
            boolean up = true;
            for (int i = 1; i < lows.size(); i++)
                if (lows.get(i) < lows.get(i - 1) + 1) {
                    up = false;
                    break;
                }
            double rise = lows.get(lows.size() - 1) - lows.get(0);
            if (up && rise >= 20 && lows.get(lows.size() - 1) >= 50) {
                climbing = true;
                climbText = String.format(Locale.ROOT, "Over the last %d hours, even the lowest memory use (right after garbage collection) went up every half hour: from %.0f%% to %.0f%% of max. That is typical of a memory leak; if it goes on, the server will run out of memory.",
                        lows.size() / 2, lows.get(0), lows.get(lows.size() - 1));
            }
        }
    }

    private static JsonObject event(String kind, String title, String text, String value, String normal, List<Point> pts) {
        JsonObject o = new JsonObject();
        o.addProperty("kind", kind);
        o.addProperty("title", title);
        o.addProperty("explanation", text);
        o.addProperty("value", value);
        if (!normal.isEmpty()) o.addProperty("normal", normal);
        JsonArray series = new JsonArray();
        for (Point x : pts) {
            JsonArray r = new JsonArray();
            r.add(x.t);
            r.add(Math.round(x.tps * 10) / 10.0);
            r.add(x.memUsedMb);
            r.add(x.memMaxMb);
            r.add(x.players);
            series.add(r);
        }
        o.add("series", series);   // [time, tps, memory used MB, memory max MB, players], every 10 s, last 30 minutes
        return o;
    }

    private static List<Point> since(List<Point> pts, long from) {
        List<Point> out = new ArrayList<>();
        for (Point x : pts) if (x.t >= from) out.add(x);
        return out;
    }

    private static int minUsed(List<Point> pts) {
        return pts.stream().mapToInt(Point::memUsedMb).min().orElse(0);
    }

    private static int pct(int used, int max) {
        return max <= 0 ? 0 : (int) Math.round(100.0 * used / max);
    }

    private static double median(double[] sorted) {
        int n = sorted.length;
        return n == 0 ? 0 : n % 2 == 1 ? sorted[n / 2] : (sorted[n / 2 - 1] + sorted[n / 2]) / 2;
    }
}
