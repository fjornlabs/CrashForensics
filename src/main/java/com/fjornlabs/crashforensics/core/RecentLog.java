package com.fjornlabs.crashforensics.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Small bounded memory of recent network errors and the last "Can't keep up" warning. Thread-safe.
 */
public final class RecentLog {
    public record Entry(long wallMs, String text) {
    }

    private static final int MAX_ERRORS = 32;

    private final ArrayDeque<Entry> errors = new ArrayDeque<>();
    private Entry lastLag;

    public synchronized void addError(long wallMs, String text) {
        if (errors.size() >= MAX_ERRORS) errors.removeFirst();
        errors.addLast(new Entry(wallMs, text));
    }

    public synchronized void setLag(long wallMs, String text) {
        lastLag = new Entry(wallMs, text);
    }

    public synchronized Entry lastLag() {
        return lastLag;
    }

    /**
     * Errors with fromMs <= time <= toMs, oldest first.
     */
    public synchronized List<Entry> errorsBetween(long fromMs, long toMs) {
        List<Entry> out = new ArrayList<>();
        for (Entry e : errors) {
            if (e.wallMs() >= fromMs && e.wallMs() <= toMs) out.add(e);
        }
        return out;
    }
}
