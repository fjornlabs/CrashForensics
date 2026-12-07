package com.fjornlabs.crashforensics.core;

import com.google.gson.JsonObject;

import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.util.*;

/**
 * Watches the server process while it runs, every 10 s, on top of TPS and memory (HealthWatch): CPU use, time lost to
 * garbage collection, and tick-time spikes (stutter: most ticks are fine but some take far too long, which the average
 * hides). Values come from the JVM itself; when spark is installed its numbers are used instead (finer CPU and tick
 * percentiles, see Sample.fromSpark). Reports, at most once per cooldown each:
 * <ul>
 *   <li>cpu-high: the server process used 90 %+ of the CPU for 2 minutes;</li>
 *   <li>gc-pressure: 15 %+ of the time went to garbage collection over 2 minutes, or collections took 1 s+ on average;</li>
 *   <li>tick-spikes: for 2 minutes the slowest 5 % of ticks took 100 ms+ while the average stayed under 50 ms.</li>
 * </ul>
 */
public final class RuntimeWatch {
    /**
     * One 10-second look. cpuProcess / cpuSystem: 0..1, or -1 when unknown. gcMs / gcCount: since the previous sample.
     * msptMean / msptP95 / msptMax: of the recent ticks (-1 unknown). fromSpark: the values came from spark.
     */
    public record Sample(long t, double cpuProcess, double cpuSystem, long gcMs, long gcCount, double msptMean,
                         double msptP95, double msptMax, boolean fromSpark) {
    }

    private static final int WINDOW = 12;                    // 2 minutes of 10-second samples
    private final Deque<Sample> recent = new ArrayDeque<>();
    private final Map<String, Long> lastReport = new HashMap<>();
    private final Map<String, long[]> gcBefore = new HashMap<>();   // collector -> {count, timeMs}
    private volatile Sample latest;

    /**
     * CPU and GC from the JVM (any thread). Tick values are passed in (the server's own tick times).
     */
    public Sample sampleJvm(long now, double msptMean, double msptP95, double msptMax) {
        double proc = -1, sys = -1;
        try {
            if (ManagementFactory.getOperatingSystemMXBean() instanceof com.sun.management.OperatingSystemMXBean os) {
                proc = os.getProcessCpuLoad();
                sys = os.getCpuLoad();
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        long gcMs = 0, gcN = 0;
        try {
            List<GarbageCollectorMXBean> gcs = ManagementFactory.getGarbageCollectorMXBeans();
            for (GarbageCollectorMXBean g : gcs) {
                long c = g.getCollectionCount(), ms = g.getCollectionTime();
                if (c < 0 || ms < 0) continue;
                long[] b = gcBefore.put(g.getName(), new long[]{c, ms});
                if (b != null && c >= b[0] && ms >= b[1]) {
                    gcN += c - b[0];
                    gcMs += ms - b[1];
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
        }
        return new Sample(now, proc < 0 ? -1 : proc, sys < 0 ? -1 : sys, gcMs, gcN, msptMean, msptP95, msptMax, false);
    }

    /**
     * The mean, 95th percentile and maximum of the server's recent tick times (nanoseconds), in ms; nulls when empty.
     */
    public static double[] tickStats(long[] tickNanos) {
        if (tickNanos == null || tickNanos.length == 0) return new double[]{-1, -1, -1};
        long[] s = tickNanos.clone();
        Arrays.sort(s);
        int n = 0;
        double sum = 0;
        for (long x : s)
            if (x > 0) {
                sum += x;
                n++;
            }
        if (n == 0) return new double[]{-1, -1, -1};
        long[] v = Arrays.copyOfRange(s, s.length - n, s.length);
        double p95 = v[Math.min(v.length - 1, (int) Math.ceil(v.length * 0.95) - 1)];
        return new double[]{sum / n / 1e6, p95 / 1e6, v[v.length - 1] / 1e6};
    }

    /**
     * Feeds one sample; returns a health event (kind, title, explanation, value, ...) or null.
     */
    public synchronized JsonObject check(Sample s, long cooldownMs) {
        latest = s;
        recent.addLast(s);
        while (recent.size() > WINDOW) recent.removeFirst();
        if (recent.size() < WINDOW) return null;
        long span = Math.max(1, s.t() - recent.peekFirst().t() + 10_000);
        // CPU
        double cpuMin = 2;
        boolean cpuKnown = true;
        for (Sample x : recent) {
            if (x.cpuProcess() < 0) {
                cpuKnown = false;
                break;
            }
            cpuMin = Math.min(cpuMin, x.cpuProcess());
        }
        if (cpuKnown && cpuMin >= 0.90 && due("cpu-high", s.t(), cooldownMs)) {
            double avg = recent.stream().mapToDouble(Sample::cpuProcess).average().orElse(0);
            JsonObject ev = event("cpu-high", "Server using all the CPU",
                    String.format(Locale.ROOT, "For 2 minutes the server process used %.0f %% of the CPU on average (never under 90 %%). The server cannot keep up when the CPU is full: ticks get slow and players lag. Common causes: too many entities or busy machines (see the Lag and entity incidents), a mod stuck in a loop, world generation (pre-generating or players exploring fast), or other programs on the same host.", avg * 100),
                    String.format(Locale.ROOT, "%.0f %% CPU", avg * 100));
            if (s.cpuSystem() >= 0) ev.addProperty("cpuSystem", Math.round(s.cpuSystem() * 100));
            return ev;
        }
        // GC
        long gcMs = 0, gcN = 0;
        for (Sample x : recent) {
            gcMs += x.gcMs();
            gcN += x.gcCount();
        }
        double share = gcMs / (double) span;
        double avgPause = gcN == 0 ? 0 : gcMs / (double) gcN;
        if ((share >= 0.15 || (gcN >= 3 && avgPause >= 1000)) && due("gc-pressure", s.t(), cooldownMs)) {
            JsonObject ev = event("gc-pressure", share >= 0.15 ? "Server busy cleaning memory" : "Long memory clean-up pauses",
                    String.format(Locale.ROOT, "In the last 2 minutes Java spent %.1f s cleaning up memory (%d collections, %.0f ms each on average, %.0f %% of the time). While it cleans, the server can stall. This usually means the server is short of memory (raise -Xmx if the host has room), something fills memory fast (many entities or items, a mod that leaks), or the Java flags are not tuned for Minecraft (Aikar's flags help).",
                            gcMs / 1000.0, gcN, avgPause, share * 100),
                    String.format(Locale.ROOT, "%.0f %% of the time in GC", share * 100));
            ev.addProperty("gcMs", gcMs);
            ev.addProperty("gcCount", gcN);
            return ev;
        }
        // tick spikes: every sample in the window had a slow 5 % while the average looked fine
        boolean spiky = true;
        double worst = 0, p95Sum = 0, meanSum = 0;
        for (Sample x : recent) {
            if (x.msptP95() < 100 || x.msptMean() < 0 || x.msptMean() >= 50) {
                spiky = false;
                break;
            }
            worst = Math.max(worst, x.msptMax());
            p95Sum += x.msptP95();
            meanSum += x.msptMean();
        }
        if (spiky && due("tick-spikes", s.t(), cooldownMs)) {
            JsonObject ev = event("tick-spikes", "Server stuttering",
                    String.format(Locale.ROOT, "For 2 minutes most ticks were fine (%.0f ms on average, so TPS looks normal) but the slowest 5 %% took %.0f ms or more (up to %.0f ms). Players feel this as rubber-banding or short freezes. Typical causes: something that runs every few seconds (a farm, a hopper chain, a mod's scheduled task, autosaves), chunk loading, or garbage collection pauses.%s",
                            meanSum / WINDOW, p95Sum / WINDOW, worst, s.fromSpark() ? "" : " With spark installed, a profile of these slow ticks is taken automatically."),
                    String.format(Locale.ROOT, "slowest ticks %.0f ms", p95Sum / WINDOW));
            ev.addProperty("msptP95", Math.round(p95Sum / WINDOW));
            ev.addProperty("msptMax", Math.round(worst));
            return ev;
        }
        return null;
    }

    private boolean due(String kind, long now, long cooldownMs) {
        Long last = lastReport.get(kind);
        if (last != null && now - last < cooldownMs) return false;
        lastReport.put(kind, now);
        return true;
    }

    private static JsonObject event(String kind, String title, String explanation, String value) {
        JsonObject o = new JsonObject();
        o.addProperty("kind", kind);
        o.addProperty("title", title);
        o.addProperty("explanation", explanation);
        o.addProperty("value", value);
        return o;
    }

    /**
     * For the panel's Server now: the latest values (GC as the last 2 minutes), or null before the first sample.
     */
    public synchronized JsonObject json() {
        Sample s = latest;
        if (s == null) return null;
        JsonObject o = new JsonObject();
        if (s.cpuProcess() >= 0) o.addProperty("cpuProcess", Math.round(s.cpuProcess() * 1000) / 10.0);
        if (s.cpuSystem() >= 0) o.addProperty("cpuSystem", Math.round(s.cpuSystem() * 1000) / 10.0);
        long gcMs = 0, gcN = 0;
        for (Sample x : recent) {
            gcMs += x.gcMs();
            gcN += x.gcCount();
        }
        o.addProperty("gcMs2min", gcMs);
        o.addProperty("gcCount2min", gcN);
        if (s.msptMean() >= 0) o.addProperty("msptMean", Math.round(s.msptMean() * 10) / 10.0);
        if (s.msptP95() >= 0) o.addProperty("msptP95", Math.round(s.msptP95() * 10) / 10.0);
        if (s.msptMax() >= 0) o.addProperty("msptMax", Math.round(s.msptMax() * 10) / 10.0);
        o.addProperty("source", s.fromSpark() ? "spark" : "java");
        return o;
    }
}
