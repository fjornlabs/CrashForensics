package com.fjornlabs.crashforensics.core;

import java.util.regex.Pattern;

/**
 * Matches patterns written by staff with a time limit, so a badly written one (catastrophic backtracking) cannot freeze
 * the server. Running out of time or stack counts as "does not match". The analyzer has its own limit per rule.
 */
public final class SafeRegex {
    private static final long LIMIT_NS = 50_000_000L;

    private SafeRegex() {
    }

    public static boolean matches(Pattern p, String text) {
        try {
            return p.matcher(new Timed(text, System.nanoTime() + LIMIT_NS)).matches();
        } catch (OutOfTime | StackOverflowError e) {
            return false;
        }
    }

    private static final class OutOfTime extends RuntimeException {
        OutOfTime() {
            super(null, null, false, false);
        }
    }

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
            if ((++calls & 0x3FF) == 0 && System.nanoTime() - deadline > 0) throw new OutOfTime();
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
