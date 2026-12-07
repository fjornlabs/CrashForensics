package com.fjornlabs.crashforensics.analyzer;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Loads rules from JSON. Format: {"rules":[{...}]}.
 * Built-in rules come from the jar; an optional staff file with the same format is merged on top:
 * same id replaces the built-in rule, "disabled": true removes it, new ids are added.
 * A broken rule never breaks the others; it is reported in {@link #problems()}.
 */
public final class RuleSet {
    public static final String BUILTIN_RESOURCE = "/crashforensics-default-rules.json";
    private static final int MAX_RULES = 500;
    private static final int MAX_FILE_BYTES = 1_000_000;

    private final Map<String, Rule> rules = new LinkedHashMap<>();
    private final List<String> problems = new ArrayList<>();

    public List<Rule> rules() {
        return List.copyOf(rules.values());
    }

    public List<String> problems() {
        return List.copyOf(problems);
    }

    public static RuleSet load(Path staffFile) {
        RuleSet rs = new RuleSet();
        try (InputStream in = RuleSet.class.getResourceAsStream(BUILTIN_RESOURCE)) {
            if (in == null) rs.problems.add("built-in rules not found in the jar");
            else rs.merge(new String(in.readNBytes(MAX_FILE_BYTES), StandardCharsets.UTF_8), "built-in rules");
        } catch (IOException e) {
            rs.problems.add("could not read built-in rules: " + e.getMessage());
        }
        if (staffFile != null && Files.isRegularFile(staffFile)) {
            try {
                if (Files.size(staffFile) > MAX_FILE_BYTES)
                    rs.problems.add(staffFile.getFileName() + " is larger than 1 MB, ignored");
                else rs.merge(Files.readString(staffFile, StandardCharsets.UTF_8), staffFile.getFileName().toString());
            } catch (IOException e) {
                rs.problems.add("could not read " + staffFile.getFileName() + ": " + e.getMessage());
            }
        }
        return rs;
    }

    /**
     * For tests and embedding.
     */
    public static RuleSet fromJson(String json, String label) {
        RuleSet rs = new RuleSet();
        rs.merge(json, label);
        return rs;
    }

    @SuppressWarnings("unchecked")
    private void merge(String json, String label) {
        Object root;
        try {
            root = MiniJson.parse(json);
        } catch (IllegalArgumentException e) {
            problems.add(label + ": " + e.getMessage());
            return;
        }
        if (!(root instanceof Map) || !(((Map<String, Object>) root).get("rules") instanceof List)) {
            problems.add(label + ": expected {\"rules\": [ ... ]}");
            return;
        }
        List<Object> list = (List<Object>) ((Map<String, Object>) root).get("rules");
        int n = 0;
        for (Object o : list) {
            if (++n > MAX_RULES) {
                problems.add(label + ": more than " + MAX_RULES + " rules, rest ignored");
                break;
            }
            if (!(o instanceof Map)) {
                problems.add(label + ": rule #" + n + " is not an object");
                continue;
            }
            Map<String, Object> m = (Map<String, Object>) o;
            String id = str(m, "id", null);
            try {
                if (id == null || !id.matches("[A-Za-z0-9._-]{1,80}"))
                    throw new IllegalArgumentException("missing or invalid \"id\"");
                if (Boolean.TRUE.equals(m.get("disabled"))) {
                    rules.remove(id);
                    continue;
                }
                rules.put(id, build(id, m));
            } catch (RuntimeException e) {
                problems.add(label + ": rule " + (id == null ? "#" + n : id) + " ignored: " + e.getMessage());
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Rule build(String id, Map<String, Object> m) {
        String matchRe = str(m, "match", null);
        if (matchRe == null || matchRe.isEmpty()) throw new IllegalArgumentException("missing \"match\"");
        if (matchRe.length() > 1000) throw new IllegalArgumentException("\"match\" longer than 1000 chars");
        String sev = str(m, "severity", "warn");
        if (!List.of("critical", "error", "warn", "info").contains(sev))
            throw new IllegalArgumentException("severity must be critical, error, warn or info");
        Rule.Role role;
        try {
            role = Rule.Role.valueOf(str(m, "role", "info").toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("role must be root, fallout, info or noise");
        }
        Rule.Scope scope;
        try {
            scope = Rule.Scope.valueOf(str(m, "scope", "line").toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("scope must be line or text");
        }
        boolean log = true, crash = true;
        if (m.get("applies") instanceof List) {
            List<Object> a = (List<Object>) m.get("applies");
            log = a.contains("log");
            crash = a.contains("crash-report");
        }
        int flags = Boolean.TRUE.equals(m.get("ignoreCase")) ? Pattern.CASE_INSENSITIVE : 0;
        if (scope == Rule.Scope.TEXT) flags |= Pattern.MULTILINE;
        Pattern match = compile(matchRe, flags, "match");
        Map<String, Pattern> extract = new LinkedHashMap<>();
        if (m.get("extract") instanceof Map) {
            for (Map.Entry<String, Object> e : ((Map<String, Object>) m.get("extract")).entrySet()) {
                if (!e.getKey().matches("[A-Za-z][A-Za-z0-9]{0,30}"))
                    throw new IllegalArgumentException("extract name '" + e.getKey() + "' must be letters/digits");
                if (!(e.getValue() instanceof String))
                    throw new IllegalArgumentException("extract '" + e.getKey() + "' must be a string");
                extract.put(e.getKey(), compile((String) e.getValue(), flags & Pattern.CASE_INSENSITIVE, "extract " + e.getKey()));
            }
        }
        List<String> groupBy = new ArrayList<>();
        if (m.get("groupBy") instanceof List)
            for (Object g : (List<Object>) m.get("groupBy")) groupBy.add(String.valueOf(g));
        int context = (int) Math.max(0, Math.min(60, num(m, "context", 0)));
        return new Rule(id, sev, role, scope, log, crash, match, context, extract, groupBy,
                str(m, "title", id), str(m, "explanation", ""), str(m, "action", ""), str(m, "notes", ""), Boolean.TRUE.equals(m.get("generic")));
    }

    private static Pattern compile(String re, int flags, String what) {
        try {
            return Pattern.compile(re, flags);
        } catch (PatternSyntaxException e) {
            throw new IllegalArgumentException("bad regex in " + what + ": " + e.getDescription());
        }
    }

    private static String str(Map<String, Object> m, String k, String def) {
        Object v = m.get(k);
        return v instanceof String ? (String) v : def;
    }

    private static double num(Map<String, Object> m, String k, double def) {
        Object v = m.get(k);
        return v instanceof Double ? (Double) v : def;
    }
}
