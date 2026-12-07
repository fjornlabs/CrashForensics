package com.fjornlabs.crashforensics.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Automatic incident severity: a small point score from evidence we already have, with the reasons kept so staff can
 * see why. Staff can always override the result by hand.
 * <p>
 * disconnect type   connection broke / network error +1, client crash +1, server crash +3, timeout 0, other 0
 * active alert      the incident's recent chunks are in an alert: critical +3, high +2, medium +1, low +0
 * analyzer          best probable cause (role root) in attached logs: critical +3, error +2, warn +1
 * repeat player     same player has 3 or more incidents within 48 hours: +1
 * while joining     the disconnect happened in the login/configuration stage: -1 (usually a mod mismatch, not a crash)
 * <p>
 * 0 low, 1-2 medium, 3 high, 4 or more critical
 */
public final class SeverityRater {
    private SeverityRater() {
    }

    public record Input(String category, String alertSeverity, int analyzerRank, int playerIncidents48h, String phase) {
        public Input(String category, String alertSeverity, int analyzerRank, int playerIncidents48h) {
            this(category, alertSeverity, analyzerRank, playerIncidents48h, "");
        }
    }

    public record Rating(String severity, List<String> reasons) {
    }

    public static String alertSeverity(int count, boolean repeat, boolean popularArea) {
        String sev;
        if (repeat) sev = count >= 5 ? "high" : "medium";
        else sev = count >= 4 ? "critical" : (count == 3 ? "high" : "medium");
        if (popularArea) sev = lowered(sev);
        return sev;
    }

    /**
     * Severity of a chunk alert, including crash reports that name a block entity or entity in that chunk:
     * an alert that only comes from crash reports is medium (high from 2 players on), crash reports raise a trail alert one step.
     */
    public static String chunkAlertSeverity(int players, boolean popularArea, int crashReports, boolean onlyFromCrashReports) {
        if (onlyFromCrashReports) return players >= 2 ? "high" : "medium";
        String sev = alertSeverity(players, false, popularArea);
        return crashReports > 0 ? raised(sev) : sev;
    }

    private static String raised(String sev) {
        switch (sev) {
            case "low":
                return "medium";
            case "medium":
                return "high";
            default:
                return "critical";
        }
    }

    private static String lowered(String sev) {
        switch (sev) {
            case "critical":
                return "high";
            case "high":
                return "medium";
            default:
                return "low";
        }
    }

    public static Rating rate(Input in) {
        int pts = 0;
        List<String> why = new ArrayList<>();
        String cat = in.category() == null ? "" : in.category();
        if (cat.equals("abrupt") || cat.equals("exception")) {
            pts += 1;
            why.add("The connection broke or failed (+1)");
        } else if (cat.equals("client")) {
            pts += 1;
            why.add("The player's own game reported a crash (+1)");
        } else if (cat.equals("lag")) {
            pts += 1;
            why.add("The whole server lagged for everyone online (+1)");
        } else if (cat.equals("health")) {
            String ph = in.phase() == null ? "" : in.phase();
            if (ph.equals("memory-full")) {
                pts += 2;
                why.add("Memory is nearly full: an out-of-memory crash is close (+2)");
            } else if (ph.equals("disk-low")) {
                pts += 2;
                why.add("The disk is nearly full: saving can fail and corrupt the world (+2)");
            } else if (ph.equals("mass-disconnect")) {
                pts += 2;
                why.add("Many players were disconnected at once (+2)");
            } else {
                pts += 1;
                why.add("The server's health was out of the ordinary (+1)");
            }
        } else if (cat.equals("server")) {
            pts += 3;
            why.add("The whole server went down, so every online player was affected (+3)");
        } else if (cat.equals("report")) why.add("A player reported a problem (+0): staff read it and decide");
        else if (cat.equals("timeout")) why.add("Timed out (+0): could be the client, the network or a server stall");
        else why.add("Ordinary-looking disconnect reason (+0)");
        int a = in.alertSeverity() == null ? 0 : switch (in.alertSeverity()) {
            case "critical" -> 3;
            case "high" -> 2;
            case "medium" -> 1;
            default -> 0;
        };
        if (in.alertSeverity() != null && !in.alertSeverity().isEmpty())
            why.add("Its last chunks are in a " + in.alertSeverity() + " alert (+" + a + ")");
        pts += a;
        int r = in.analyzerRank();
        if (r <= 2) {
            int p = r == 0 ? 3 : (r == 1 ? 2 : 1);
            pts += p;
            why.add("An attached log has a probable cause rated " + (r == 0 ? "critical" : r == 1 ? "error" : "warn") + " (+" + p + ")");
        }
        if (in.playerIncidents48h() >= 3) {
            pts += 1;
            why.add("This player has " + in.playerIncidents48h() + " incidents in 48 hours (+1)");
        }
        if ("login".equals(in.phase()) || "configuration".equals(in.phase())) {
            if (pts > 0) pts -= 1;
            why.add("It happened while joining (-1): usually a mod or version mismatch rather than a crash");
        }
        String sev = pts >= 4 ? "critical" : pts == 3 ? "high" : pts >= 1 ? "medium" : "low";
        return new Rating(sev, why);
    }
}
