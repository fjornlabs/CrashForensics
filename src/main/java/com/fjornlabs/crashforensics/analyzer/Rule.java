package com.fjornlabs.crashforensics.analyzer;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * One analyzer rule. Immutable. Built by {@link RuleSet}.
 */
public final class Rule {
    public enum Role {ROOT, FALLOUT, INFO, NOISE}

    public enum Scope {LINE, TEXT}

    public final String id;
    public final String severity;          // critical | error | warn | info
    public final Role role;
    public final Scope scope;
    public final boolean appliesToLog;
    public final boolean appliesToCrashReport;
    public final Pattern match;
    public final int context;              // extra lines after the match used for extraction
    public final Map<String, Pattern> extract;
    public final List<String> groupBy;     // extracted names that define "the same finding"; empty = all
    public final String title;
    public final String explanation;
    public final String action;
    public final String notes;             // staff context from the panel; "" if none
    public final boolean generic;          // describes every crash (summary, thread, system): never a fix target

    Rule(String id, String severity, Role role, Scope scope, boolean log, boolean crash, Pattern match, int context,
         Map<String, Pattern> extract, List<String> groupBy, String title, String explanation, String action, String notes, boolean generic) {
        this.id = id;
        this.severity = severity;
        this.role = role;
        this.scope = scope;
        this.appliesToLog = log;
        this.appliesToCrashReport = crash;
        this.match = match;
        this.context = context;
        this.extract = new LinkedHashMap<>(extract);
        this.groupBy = List.copyOf(groupBy);
        this.title = title;
        this.explanation = explanation;
        this.action = action;
        this.notes = notes;
        this.generic = generic;
    }

    public int severityRank() {
        switch (severity) {
            case "critical":
                return 0;
            case "error":
                return 1;
            case "warn":
                return 2;
            default:
                return 3;
        }
    }
}
