package com.fjornlabs.crashforensics.analyzer;

import java.util.List;
import java.util.Map;

/** Result of one analysis. Plain data, safe to hand to another thread. */
public final class Report {
    public final String source;
    public final boolean crashReport;
    public final int lines;
    public final boolean truncated;
    public final List<Finding> root, fallout, info;
    public final Map<String, Integer> noise;       // rule id -> hits, hidden from the main list
    public final Map<String, Integer> overflow;    // rule id -> distinct findings not shown (cap per rule)
    public final List<String> problems;            // rule errors, timeouts, truncation notes

    Report(String source, boolean crashReport, int lines, boolean truncated, List<Finding> root, List<Finding> fallout,
           List<Finding> info, Map<String, Integer> noise, Map<String, Integer> overflow, List<String> problems) {
        this.source = source; this.crashReport = crashReport; this.lines = lines; this.truncated = truncated;
        this.root = root; this.fallout = fallout; this.info = info; this.noise = noise; this.overflow = overflow; this.problems = problems;
    }

    public boolean hasRoot() { return !root.isEmpty(); }

    public String toText() {
        StringBuilder b = new StringBuilder();
        b.append("CrashForensics analysis of ").append(source).append(" (")
                .append(crashReport ? "crash report" : "log").append(", ").append(lines).append(" lines");
        if (truncated) b.append(", only part of the file was read");
        b.append(")\n");
        if (!root.isEmpty()) {
            b.append("\nLIKELY ROOT CAUSE\n");
            for (Finding f : root) append(b, f);
        } else if (crashReport && !fallout.isEmpty()) {
            b.append("\nNo root cause found in this file. It looks like a SECONDARY crash: the real error happened earlier.\n")
             .append("Look for a paired \"-fml\" crash report from the same minute, or the first ERROR in latest.log before this crash.\n");
        } else if (crashReport && info.isEmpty()) {
            b.append("\nNo known pattern matched this crash report. That does not mean nothing is wrong; keep the file so a rule can be added.\n");
        }
        if (!fallout.isEmpty()) {
            b.append("\nFALLOUT (consequences of an earlier error; usually not the real problem)\n");
            for (Finding f : fallout) append(b, f);
        }
        if (!info.isEmpty()) {
            b.append("\nOTHER FINDINGS\n");
            for (Finding f : info) append(b, f);
        }
        if (root.isEmpty() && fallout.isEmpty() && info.isEmpty() && !crashReport) b.append("\nNo known problems found.\n");
        if (!overflow.isEmpty()) {
            b.append("\nMore distinct cases not shown:");
            for (Map.Entry<String, Integer> e : overflow.entrySet()) b.append(' ').append(e.getKey()).append(" (+").append(e.getValue()).append(')');
            b.append('\n');
        }
        if (!noise.isEmpty()) {
            b.append("\nIgnored as harmless noise:");
            for (Map.Entry<String, Integer> e : noise.entrySet()) b.append(' ').append(e.getKey()).append(" x").append(e.getValue());
            b.append('\n');
        }
        if (!problems.isEmpty()) {
            b.append("\nAnalyzer notes:\n");
            for (String p : problems) b.append("  - ").append(p).append('\n');
        }
        return b.toString();
    }

    private static void append(StringBuilder b, Finding f) {
        b.append("  [").append(f.rule.severity).append("] ").append(f.title).append("  (").append(f.rule.id)
                .append(", seen ").append(f.count).append("x, first at line ").append(f.firstLine).append(")\n");
        if (!f.explanation.isEmpty()) b.append("      ").append(f.explanation).append('\n');
        if (!f.action.isEmpty()) b.append("      Do this: ").append(f.action).append('\n');
        if (!f.rule.notes.isEmpty()) b.append("      Staff notes: ").append(f.rule.notes.replace('\n', ' ')).append('\n');
        if (!f.values.isEmpty()) {
            b.append("      Details:");
            for (Map.Entry<String, String> e : f.values.entrySet()) b.append("  ").append(e.getKey()).append('=').append(e.getValue());
            b.append('\n');
        }
    }

    /** Short form for chat/console: one line per finding, no details. */
    public String toSummary() {
        StringBuilder b = new StringBuilder();
        b.append(source).append(": ");
        if (root.isEmpty() && fallout.isEmpty() && info.isEmpty()) return b.append("no known problems found\n").toString();
        b.append(root.size()).append(" root cause, ").append(fallout.size()).append(" fallout, ").append(info.size()).append(" other\n");
        for (Finding f : root) b.append("  ROOT [").append(f.rule.severity).append("] ").append(f.title).append(": ").append(f.explanation).append('\n');
        for (Finding f : fallout) b.append("  fallout: ").append(f.title).append('\n');
        for (Finding f : info) b.append("  [").append(f.rule.severity).append("] ").append(f.title).append(" x").append(f.count).append('\n');
        return b.toString();
    }

    public String toJson() {
        StringBuilder b = new StringBuilder("{\"source\":").append(q(source))
                .append(",\"type\":").append(q(crashReport ? "crash-report" : "log"))
                .append(",\"lines\":").append(lines).append(",\"truncated\":").append(truncated);
        arr(b, "root", root); arr(b, "fallout", fallout); arr(b, "info", info);
        b.append(",\"noise\":{");
        boolean first = true;
        for (Map.Entry<String, Integer> e : noise.entrySet()) { if (!first) b.append(','); first = false; b.append(q(e.getKey())).append(':').append(e.getValue()); }
        b.append("},\"problems\":[");
        first = true;
        for (String p : problems) { if (!first) b.append(','); first = false; b.append(q(p)); }
        return b.append("]}").toString();
    }

    private static void arr(StringBuilder b, String name, List<Finding> list) {
        b.append(",\"").append(name).append("\":[");
        boolean first = true;
        for (Finding f : list) {
            if (!first) b.append(','); first = false;
            b.append("{\"rule\":").append(q(f.rule.id)).append(",\"severity\":").append(q(f.rule.severity))
                    .append(",\"title\":").append(q(f.title)).append(",\"count\":").append(f.count)
                    .append(",\"firstLine\":").append(f.firstLine)
                    .append(",\"explanation\":").append(q(f.explanation)).append(",\"action\":").append(q(f.action)).append(",\"notes\":").append(q(f.rule.notes)).append(",\"values\":{");
            boolean fv = true;
            for (Map.Entry<String, String> e : f.values.entrySet()) { if (!fv) b.append(','); fv = false; b.append(q(e.getKey())).append(':').append(q(e.getValue())); }
            b.append("}}");
        }
        b.append(']');
    }

    static String q(String s) {
        StringBuilder b = new StringBuilder("\"");
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '"': b.append("\\\""); break;
                case '\\': b.append("\\\\"); break;
                case '\n': b.append("\\n"); break;
                case '\r': b.append("\\r"); break;
                case '\t': b.append("\\t"); break;
                default: if (c < 0x20) b.append(String.format("\\u%04x", (int) c)); else b.append(c);
            }
        }
        return b.append('"').toString();
    }
}
