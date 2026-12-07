package com.fjornlabs.crashforensics.core;

import java.util.ArrayList;
import java.util.List;

/**
 * One overall grade for the server, from the last half hour of samples plus recent incidents and alerts.
 * Advice only: nothing here ever restarts or changes anything. Pure function, no Minecraft classes.
 */
public final class HealthGrade {
    private HealthGrade() {
    }

    public record Result(String grade, int score, String label, String advice, List<String> reasons) {
    }

    public static Result compute(List<ServerStats.Sample> samples, long nowMs, int incidents24h, int highAlerts, int criticalAlerts) {
        int score = 100;
        List<String> why = new ArrayList<>();
        List<ServerStats.Sample> recent = new ArrayList<>();
        for (ServerStats.Sample s : samples) if (nowMs - s.t() <= 30 * 60_000L) recent.add(s);
        if (recent.size() >= 3) {
            double tps = 0, worst = 20, heap = 0;
            for (ServerStats.Sample s : recent) {
                tps += s.tps();
                worst = Math.min(worst, s.tps());
                heap += s.heapMaxMb() > 0 ? (double) s.heapUsedMb() / s.heapMaxMb() : 0;
            }
            tps /= recent.size();
            heap /= recent.size();
            if (tps < 19.5) {
                int p = (int) Math.min(40, Math.round((20 - tps) * 5));
                score -= p;
                why.add(String.format("Average TPS over the last 30 minutes is %.1f (-%d).", tps, p));
            }
            if (worst < 12) {
                score -= 10;
                why.add(String.format("TPS dropped to %.1f at the worst moment (-10).", worst));
            }
            if (heap > 0.92) {
                score -= 20;
                why.add(String.format("Memory is almost full (%.0f%% of the heap, -20).", heap * 100));
            } else if (heap > 0.85) {
                score -= 10;
                why.add(String.format("Memory use is high (%.0f%% of the heap, -10).", heap * 100));
            }
        } else why.add("Not enough samples yet for TPS and memory (needs a few minutes of uptime).");
        if (incidents24h > 0) {
            int p = Math.min(30, incidents24h * 3);
            score -= p;
            why.add(incidents24h + " incident(s) in the last 24 hours (-" + p + ").");
        }
        if (criticalAlerts > 0) {
            int p = Math.min(20, criticalAlerts * 10);
            score -= p;
            why.add(criticalAlerts + " critical alert(s) (-" + p + ").");
        }
        if (highAlerts > 0) {
            int p = Math.min(10, highAlerts * 5);
            score -= p;
            why.add(highAlerts + " high alert(s) (-" + p + ").");
        }
        score = Math.max(0, Math.min(100, score));
        String grade = score >= 90 ? "A" : score >= 80 ? "B" : score >= 65 ? "C" : score >= 50 ? "D" : "F";
        String label, advice;
        if (score >= 80) {
            label = "Healthy";
            advice = "Nothing needs attention.";
        } else if (score >= 50) {
            label = "Watch";
            advice = "Check the reasons below before a restart or an event.";
        } else {
            label = "Needs attention";
            advice = "Look at the alerts and the server load before letting more players in or restarting.";
        }
        if (why.isEmpty()) why.add("No problems found.");
        return new Result(grade, score, label, advice, why);
    }
}
