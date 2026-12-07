package com.fjornlabs.crashforensics.analyzer;

import com.fjornlabs.crashforensics.core.Redactor;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs a {@link RuleSet} over a log or crash report. 
 * Everything is bounded: input size, line length, distinct findings per rule, and a time budget per rule
 * so a bad regex in a staff rules file cannot hang the server.
 */
public final class Analyzer {
    public static final int MAX_CHARS = 8_000_000;
    public static final int MAX_LINE = 4000;
    public static final int MAX_DISTINCT_PER_RULE = 5;
    public static final long RULE_BUDGET_MS = 2000;
    private static final Pattern TEMPLATE = Pattern.compile("\\$\\{([A-Za-z][A-Za-z0-9]*)}");

    private final RuleSet rules;

    public Analyzer(RuleSet rules) {
        this.rules = rules;
    }

    /**
     * Reads at most {@link #MAX_CHARS}: the START of a crash report, the END of a log.
     */
    public Report analyzeFile(Path file) throws IOException {
        long size = Files.size(file);
        boolean truncated = size > MAX_CHARS;
        byte[] data;
        try (RandomAccessFile f = new RandomAccessFile(file.toFile(), "r")) {
            byte[] head = new byte[(int) Math.min(64, size)];
            f.readFully(head);
            boolean crash = new String(head, StandardCharsets.UTF_8).startsWith("---- Minecraft Crash Report");
            long from = (truncated && !crash) ? size - MAX_CHARS : 0;
            data = new byte[(int) Math.min(size - from, MAX_CHARS)];
            f.seek(from);
            f.readFully(data);
        }
        String text = new String(data, StandardCharsets.UTF_8);
        if (truncated && !text.startsWith("---- Minecraft Crash Report")) {
            int nl = text.indexOf('\n');
            if (nl >= 0) text = text.substring(nl + 1); // drop the cut first line
        }
        return analyze(text, file.getFileName().toString(), truncated);
    }

    public Report analyze(String text, String source, boolean truncated) {
        List<String> problems = new ArrayList<>(rules.problems());
        if (text.length() > MAX_CHARS) {
            text = text.substring(0, MAX_CHARS);
            truncated = true;
        }
        boolean crash = text.substring(0, Math.min(500, text.length())).contains("---- Minecraft Crash Report ----");
        String[] lines = text.split("\r?\n", -1);
        int[] lineStart = new int[lines.length];
        int off = 0;
        for (int i = 0; i < lines.length; i++) {
            lineStart[i] = off;
            off += lines[i].length() + 1;
        }
        // text with normalised newlines so offsets match lineStart
        String norm = String.join("\n", lines);

        Map<String, Agg> aggs = new LinkedHashMap<>();
        Map<String, Integer> noise = new LinkedHashMap<>();
        Map<String, Integer> overflow = new LinkedHashMap<>();
        Map<String, Set<String>> distinct = new LinkedHashMap<>();

        for (Rule r : rules.rules()) {
            if (crash ? !r.appliesToCrashReport : !r.appliesToLog) continue;
            long deadline = System.nanoTime() + RULE_BUDGET_MS * 1_000_000L;
            try {
                if (r.scope == Rule.Scope.LINE) {
                    for (int i = 0; i < lines.length; i++) {
                        String ln = lines[i].length() > MAX_LINE ? lines[i].substring(0, MAX_LINE) : lines[i];
                        Matcher m = r.match.matcher(new Timed(ln, deadline));
                        if (m.find()) hit(r, m, lines, i, noise, aggs, overflow, distinct);
                    }
                } else {
                    Matcher m = r.match.matcher(new Timed(norm, deadline));
                    while (m.find()) {
                        int idx = Arrays.binarySearch(lineStart, m.start());
                        if (idx < 0) idx = -idx - 2;
                        hit(r, m, lines, Math.max(0, idx), noise, aggs, overflow, distinct);
                        if (m.end() == m.start() && !(m.end() < norm.length())) break;
                    }
                }
            } catch (Timeout t) {
                problems.add("rule " + r.id + " was too slow on this file and was stopped (check its regex)");
            } catch (RuntimeException e) {
                problems.add("rule " + r.id + " failed: " + e.getClass().getSimpleName());
            }
        }

        List<Finding> root = new ArrayList<>(), fallout = new ArrayList<>(), info = new ArrayList<>();
        for (Agg a : aggs.values()) {
            Finding f = new Finding(a.rule, a.count, a.firstLine, a.values, fill(a.rule.title, a.values), fill(a.rule.explanation, a.values), fill(a.rule.action, a.values));
            switch (a.rule.role) {
                case ROOT:
                    root.add(f);
                    break;
                case FALLOUT:
                    fallout.add(f);
                    break;
                default:
                    info.add(f);
            }
        }
        Finding freeze = FreezeDiagnosis.diagnose(lines, crash);
        if (freeze != null) root.add(freeze);
        Comparator<Finding> bySeverity = Comparator.comparingInt((Finding f) -> f.rule.severityRank()).thenComparingInt(f -> f.firstLine);
        root.sort(bySeverity);
        fallout.sort(bySeverity);
        info.sort(Comparator.comparingInt((Finding f) -> f.rule.severityRank()).thenComparing(f -> -f.count));
        if (truncated)
            problems.add("file was larger than " + (MAX_CHARS / 1_000_000) + " MB; only part of it was analyzed");
        return new Report(source, crash, lines.length, truncated, root, fallout, info, noise, overflow, problems);
    }

    private void hit(Rule r, Matcher m, String[] lines, int lineIdx, Map<String, Integer> noise,
                     Map<String, Agg> aggs, Map<String, Integer> overflow, Map<String, Set<String>> distinct) {
        if (r.role == Rule.Role.NOISE) {
            noise.merge(r.id, 1, Integer::sum);
            return;
        }
        Map<String, String> vals = new LinkedHashMap<>();
        for (String name : r.match.namedGroups().keySet()) put(vals, name, m.group(name));
        if (!r.extract.isEmpty()) {
            String ctx = context(lines, lineIdx, r.context);
            for (Map.Entry<String, Pattern> e : r.extract.entrySet()) {
                Matcher em = e.getValue().matcher(ctx.length() > 20000 ? ctx.substring(0, 20000) : ctx);
                if (em.find()) {
                    String v;
                    if (e.getValue().namedGroups().containsKey(e.getKey())) v = em.group(e.getKey());
                    else v = em.groupCount() >= 1 ? em.group(1) : em.group();
                    put(vals, e.getKey(), v);
                }
            }
        }
        StringBuilder key = new StringBuilder(r.id);
        if (r.groupBy.isEmpty()) for (String v : vals.values()) key.append('|').append(v);
        else for (String g : r.groupBy) key.append('|').append(vals.getOrDefault(g, ""));
        String k = key.toString();
        Agg a = aggs.get(k);
        if (a != null) {
            a.count++;
            return;
        }
        Set<String> seen = distinct.computeIfAbsent(r.id, x -> new HashSet<>());
        if (seen.size() >= MAX_DISTINCT_PER_RULE) {
            overflow.merge(r.id, seen.add(k) ? 1 : 0, Integer::sum);
            return;
        }
        seen.add(k);
        aggs.put(k, new Agg(r, lineIdx + 1, vals));
    }

    private static void put(Map<String, String> vals, String name, String v) {
        if (v != null) vals.put(name, Redactor.clean(v, 200));
    }

    /**
     * The matched line plus up to n following lines, stopping at the next "-- Section --" header.
     */
    private static String context(String[] lines, int idx, int n) {
        StringBuilder b = new StringBuilder(MAX_LINE);
        b.append(lines[idx].length() > MAX_LINE ? lines[idx].substring(0, MAX_LINE) : lines[idx]);
        for (int j = idx + 1; j <= idx + n && j < lines.length; j++) {
            if (lines[j].startsWith("-- ")) break;
            b.append('\n').append(lines[j].length() > MAX_LINE ? lines[j].substring(0, MAX_LINE) : lines[j]);
        }
        return b.toString();
    }

    static String fill(String template, Map<String, String> vals) {
        if (template.isEmpty()) return template;
        Matcher m = TEMPLATE.matcher(template);
        StringBuilder b = new StringBuilder();
        while (m.find()) m.appendReplacement(b, Matcher.quoteReplacement(vals.getOrDefault(m.group(1), "?")));
        m.appendTail(b);
        return b.toString();
    }

    private static final class Agg {
        final Rule rule;
        final int firstLine;
        final Map<String, String> values;
        int count = 1;

        Agg(Rule rule, int firstLine, Map<String, String> values) {
            this.rule = rule;
            this.firstLine = firstLine;
            this.values = values;
        }
    }

    private static final class Timeout extends RuntimeException {
        Timeout() {
            super(null, null, false, false);
        }
    }

    /**
     * CharSequence that aborts a regex run once its deadline passes (guards against catastrophic backtracking).
     */
    private static final class Timed implements CharSequence {
        private final CharSequence s;
        private final long deadline;
        private int calls;

        Timed(CharSequence s, long deadline) {
            this.s = s;
            this.deadline = deadline;
        }

        @Override
        public char charAt(int i) {
            if ((++calls & 0x3FFF) == 0 && System.nanoTime() > deadline) throw new Timeout();
            return s.charAt(i);
        }

        @Override
        public int length() {
            return s.length();
        }

        @Override
        public CharSequence subSequence(int a, int b) {
            return new Timed(s.subSequence(a, b), deadline);
        }

        @Override
        public String toString() {
            return s.toString();
        }
    }
}
