package com.fjornlabs.crashforensics.analyzer;

import java.util.Map;

/**
 * One distinct problem found by a rule, with how often it appeared. Immutable once the report is built.
 */
public final class Finding {
    public final Rule rule;
    public final int count;
    public final int firstLine;          // 1-based
    public final Map<String, String> values;
    public final String title;           // placeholders already filled in
    public final String explanation;
    public final String action;

    Finding(Rule rule, int count, int firstLine, Map<String, String> values, String title, String explanation, String action) {
        this.rule = rule;
        this.count = count;
        this.firstLine = firstLine;
        this.values = values;
        this.title = title;
        this.explanation = explanation;
        this.action = action;
    }
}
