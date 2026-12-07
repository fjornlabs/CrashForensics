package com.fjornlabs.crashforensics.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.List;

/**
 * What the player did in the last few minutes that only their own game sees: keybinds pressed (the action's name, like
 * "Open/Close Inventory (E)", never other keys or typed text) and screens opened and closed. Written to
 * crash-forensics-client/actions.txt every few seconds, so that after a crash (when the game is gone) the upload, or the
 * helper process, can still send it. Plain Java: the helper runs without Minecraft.
 */
public final class ActionLog {
    private record Entry(long firstMs, long lastMs, String text, int count) {
    }

    private static final int MAX_ENTRIES = 400;
    private static final long MERGE_MS = 3_000;
    static final String FILE = "actions.txt", UPLOAD_NAME = "client-actions.txt";
    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("HH:mm:ss");

    private static final ArrayDeque<Entry> entries = new ArrayDeque<>();
    private static volatile boolean enabled = false;
    private static volatile long keepMs = 5 * 60_000L;
    private static boolean dirty;

    private ActionLog() {
    }

    public static void configure(boolean on, int minutes) {
        enabled = on && minutes > 0;
        keepMs = Math.max(1, Math.min(30, minutes)) * 60_000L;
        if (!enabled) synchronized (ActionLog.class) {
            entries.clear();
            dirty = true;
        }
    }

    public static boolean enabled() {
        return enabled;
    }

    public static synchronized void add(String text) {
        if (!enabled) return;
        long now = System.currentTimeMillis();
        Entry last = entries.peekLast();
        if (last != null && last.text().equals(text) && now - last.lastMs() <= MERGE_MS) {
            entries.removeLast();
            entries.addLast(new Entry(last.firstMs(), now, text, last.count() + 1));
        } else entries.addLast(new Entry(now, now, text, 1));
        while (!entries.isEmpty() && (entries.size() > MAX_ENTRIES || now - entries.peekFirst().lastMs() > keepMs))
            entries.removeFirst();
        dirty = true;
    }

    /**
     * The last minutes as text, oldest first; "" when nothing was recorded.
     */
    public static synchronized String text(long now) {
        List<Entry> list = entries.stream().filter(e -> now - e.lastMs() <= keepMs).toList();
        if (list.isEmpty()) return "";
        ZoneId zone = ZoneId.systemDefault();
        StringBuilder b = new StringBuilder();
        b.append("# What the player did in their game in the last ").append(keepMs / 60_000).append(" minutes: keybinds and screens.\n");
        b.append("# Times are the player's clock (").append(zone.getId()).append("). Other keys and typed text are never recorded.\n");
        for (Entry e : list) {
            b.append(TIME.format(Instant.ofEpochMilli(e.firstMs()).atZone(zone))).append("  ").append(e.text());
            if (e.count() > 1) b.append("  x").append(e.count()).append(" (until ").append(TIME.format(Instant.ofEpochMilli(e.lastMs()).atZone(zone))).append(')');
            b.append('\n');
        }
        return b.toString();
    }

    /**
     * Writes actions.txt when something changed (called every few seconds).
     */
    public static void save(Path stateDir) {
        String t;
        synchronized (ActionLog.class) {
            if (!dirty) return;
            dirty = false;
            t = text(System.currentTimeMillis());
        }
        try {
            Files.createDirectories(stateDir);
            Path f = stateDir.resolve(FILE), tmp = stateDir.resolve(FILE + ".tmp");
            Files.writeString(tmp, t, StandardCharsets.UTF_8);
            Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (IOException | RuntimeException ignored) {
            // the next save tries again
        }
    }

    /**
     * For an upload right now (bug report, lost connection); null when nothing was recorded.
     */
    public static CrashCollector.File current() {
        String t = text(System.currentTimeMillis());
        return t.isEmpty() ? null : new CrashCollector.File(UPLOAD_NAME, "other", t);
    }

    /**
     * For a crash upload after the game is gone: actions.txt, if the crashed session wrote it (changed after sinceMs).
     */
    public static CrashCollector.File fromFile(Path stateDir, long sinceMs) {
        try {
            Path f = stateDir.resolve(FILE);
            if (!Files.isRegularFile(f) || Files.size(f) > 200_000 || Files.getLastModifiedTime(f).toMillis() < sinceMs) return null;
            String t = Files.readString(f, StandardCharsets.UTF_8);
            return t.isBlank() ? null : new CrashCollector.File(UPLOAD_NAME, "other", t);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }
}
