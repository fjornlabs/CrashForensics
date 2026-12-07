package com.fjornlabs.crashforensics.core;

import com.google.gson.JsonObject;

import java.lang.reflect.Method;

/**
 * Live numbers from the spark mod's public API, when spark is installed (never required, no build dependency: looked up
 * by name). TPS over 10 s / 1 / 5 / 15 minutes, tick times (mean, 95th percentile, max over 10 s and 1 minute) and CPU use
 * of the process and the whole machine. Any failure (no spark, another API version) just means "no spark numbers".
 */
public final class SparkLive {
    private SparkLive() {
    }

    private static volatile Object spark;
    private static volatile long lastTryMs;
    private static volatile boolean broken;

    /**
     * spark's API object, or null (looked up again at most once a minute: spark may finish loading after us).
     */
    private static Object spark() {
        Object s = spark;
        if (s != null || broken) return s;
        long now = System.currentTimeMillis();
        if (now - lastTryMs < 60_000) return null;
        lastTryMs = now;
        try {
            Class<?> p = Class.forName("me.lucko.spark.api.SparkProvider");
            s = p.getMethod("get").invoke(null);
            spark = s;
            return s;
        } catch (ClassNotFoundException e) {
            broken = true;   // not installed
            return null;
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null;     // installed but not ready yet
        }
    }

    public static boolean available() {
        return spark() != null;
    }

    /**
     * Polls spark now: {tps10s, tps1m, tps5m, tps15m, msptMean, msptMedian, msptP95, msptMax (10 s), msptP95Minute,
     * cpuProcess10s, cpuProcess1m, cpuSystem1m} (CPU as 0..1), only the values spark has; null without spark.
     */
    public static JsonObject poll() {
        Object s = spark();
        if (s == null) return null;
        JsonObject o = new JsonObject();
        try {
            ClassLoader cl = s.getClass().getClassLoader();
            Class<?> api = Class.forName("me.lucko.spark.api.Spark", true, cl);
            Class<?> window = Class.forName("me.lucko.spark.api.statistic.StatisticWindow", true, cl);
            Class<?> dbl = Class.forName("me.lucko.spark.api.statistic.types.DoubleStatistic", true, cl);
            Class<?> gen = Class.forName("me.lucko.spark.api.statistic.types.GenericStatistic", true, cl);
            Class<?> avg = Class.forName("me.lucko.spark.api.statistic.misc.DoubleAverageInfo", true, cl);
            Method dPoll = dbl.getMethod("poll", window), gPoll = gen.getMethod("poll", window);

            Object tps = api.getMethod("tps").invoke(s);
            if (tps != null) {
                Class<?> w = Class.forName("me.lucko.spark.api.statistic.StatisticWindow$TicksPerSecond", true, cl);
                put(o, "tps10s", (double) dPoll.invoke(tps, constant(w, "SECONDS_10")));
                put(o, "tps1m", (double) dPoll.invoke(tps, constant(w, "MINUTES_1")));
                put(o, "tps5m", (double) dPoll.invoke(tps, constant(w, "MINUTES_5")));
                put(o, "tps15m", (double) dPoll.invoke(tps, constant(w, "MINUTES_15")));
            }
            Object mspt = api.getMethod("mspt").invoke(s);
            if (mspt != null) {
                Class<?> w = Class.forName("me.lucko.spark.api.statistic.StatisticWindow$MillisPerTick", true, cl);
                Object a10 = gPoll.invoke(mspt, constant(w, "SECONDS_10"));
                put(o, "msptMean", (double) avg.getMethod("mean").invoke(a10));
                put(o, "msptMedian", (double) avg.getMethod("percentile", double.class).invoke(a10, 0.5));
                put(o, "msptP95", (double) avg.getMethod("percentile", double.class).invoke(a10, 0.95));
                put(o, "msptMax", (double) avg.getMethod("max").invoke(a10));
                Object a1 = gPoll.invoke(mspt, constant(w, "MINUTES_1"));
                put(o, "msptP95Minute", (double) avg.getMethod("percentile", double.class).invoke(a1, 0.95));
            }
            Class<?> cw = Class.forName("me.lucko.spark.api.statistic.StatisticWindow$CpuUsage", true, cl);
            Object cpuP = api.getMethod("cpuProcess").invoke(s), cpuS = api.getMethod("cpuSystem").invoke(s);
            if (cpuP != null) {
                put(o, "cpuProcess10s", (double) dPoll.invoke(cpuP, constant(cw, "SECONDS_10")));
                put(o, "cpuProcess1m", (double) dPoll.invoke(cpuP, constant(cw, "MINUTES_1")));
            }
            if (cpuS != null) put(o, "cpuSystem1m", (double) dPoll.invoke(cpuS, constant(cw, "MINUTES_1")));
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return o.isEmpty() ? null : o;
        }
        return o;
    }

    private static Object constant(Class<?> enumClass, String name) {
        for (Object c : enumClass.getEnumConstants()) if (((Enum<?>) c).name().equals(name)) return c;
        throw new IllegalStateException("no " + name);
    }

    private static void put(JsonObject o, String k, double v) {
        if (!Double.isNaN(v) && !Double.isInfinite(v) && v >= 0) o.addProperty(k, Math.round(v * 1000) / 1000.0);
    }
}
