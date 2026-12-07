package com.fjornlabs.crashforensics.client;

import com.fjornlabs.crashforensics.incident.ClientUploads;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

/**
 * Finds what the previous (crashed) session left behind: the newest crash report, hs_err_pid*.log, and the previous
 * session's log (the game renames latest.log to logs/DATE-N.log.gz at the next start). Text is cut to size and redacted
 * (IP addresses, user names in paths, tokens) before it leaves this class.
 */
public final class CrashCollector {
    public record File(String name, String kind, String text) {
    }

    /**
     * crashTimeMs 0 = unknown. hasCrashFile = a crash report or hs_err file exists for that session.
     */
    public record Collected(List<File> files, long crashTimeMs, boolean hasCrashFile, String key) {
    }

    private static final int CRASH_REPORT_CHARS = 400_000;
    private static final int HS_ERR_CHARS = 200_000;
    private static final long MAX_GZ_READ = 16L * 1024 * 1024;

    private CrashCollector() {
    }

    /**
     * liveLog = the game just died and logs/latest.log is still the crashed session's log (helper process); otherwise the rotated .log.gz.
     */
    public static Collected collect(Path gameDir, long prevStartMs, long lastAliveMs, long maxChars, boolean liveLog) {
        List<File> out = new ArrayList<>();
        long budget = Math.max(10_000, maxChars);
        long crashTime = 0;
        String key = "";
        boolean crashFile = false;

        Optional<Path> report = newest(gameDir.resolve("crash-reports"), "*.txt", prevStartMs);
        if (report.isPresent()) {
            String t = readText(report.get(), (int) Math.min(CRASH_REPORT_CHARS, budget), true);
            if (!t.isBlank()) {
                out.add(new File(report.get().getFileName().toString(), "crash-report", ClientUploads.redact(t)));
                budget -= t.length();
            }
            crashTime = mtime(report.get());
            key = "crash:" + report.get().getFileName() + ":" + crashTime;
            crashFile = true;
        }
        Optional<Path> hs = newest(gameDir, "hs_err_pid*.log", prevStartMs);
        if (hs.isPresent()) {
            String t = readText(hs.get(), (int) Math.min(HS_ERR_CHARS, Math.max(0, budget)), true);
            if (!t.isBlank()) {
                out.add(new File(hs.get().getFileName().toString(), "hs-err", ClientUploads.redact(t)));
                budget -= t.length();
            }
            if (crashTime == 0) crashTime = mtime(hs.get());
            if (key.isEmpty()) key = "hs:" + hs.get().getFileName() + ":" + mtime(hs.get());
            crashFile = true;
        }
        if (liveLog) {
            Path live = gameDir.resolve("logs").resolve("latest.log");
            if (Files.isRegularFile(live) && budget > 1000) {
                String t = readText(live, (int) Math.min(600_000, budget), false);
                int nl = t.indexOf('\n');
                if (nl >= 0 && nl < 4000 && t.length() >= 600_000) t = t.substring(nl + 1);
                if (!t.isBlank()) out.add(new File("latest.log", "log", ClientUploads.redact(t)));
                if (crashTime == 0) crashTime = mtime(live);
            }
        }
        Optional<Path> log = liveLog ? Optional.empty() : newest(gameDir.resolve("logs"), "*.log.gz", prevStartMs);
        if (log.isPresent() && budget > 1000) {
            String t = readGzTail(log.get(), (int) Math.min(600_000, budget));
            if (!t.isBlank())
                out.add(new File(log.get().getFileName().toString().replaceAll("\\.gz$", ""), "log", ClientUploads.redact(t)));
        }
        if (crashTime == 0) crashTime = lastAliveMs > 0 ? lastAliveMs : System.currentTimeMillis();
        if (key.isEmpty()) key = "unclean:" + prevStartMs;
        return new Collected(out, crashTime, crashFile, key);
    }

    /**
     * The running game's logs/latest.log (its last part, redacted), or null. For the log sent after a lost connection.
     */
    public static File liveLog(Path gameDir, int maxChars) {
        Path live = gameDir.resolve("logs").resolve("latest.log");
        if (!Files.isRegularFile(live)) return null;
        String t = readText(live, Math.max(10_000, Math.min(600_000, maxChars)), false);
        int nl = t.indexOf('\n');
        if (nl >= 0 && nl < 4000 && t.length() >= 10_000) t = t.substring(nl + 1);
        return t.isBlank() ? null : new File("latest.log", "log", ClientUploads.redact(t));
    }

    /**
     * Newest regular file matching the glob whose modification time is at or after sinceMs.
     */
    private static Optional<Path> newest(Path dir, String glob, long sinceMs) {
        if (sinceMs <= 0 || !Files.isDirectory(dir)) return Optional.empty();
        return stream(dir, glob).filter(Files::isRegularFile).filter(p -> mtime(p) >= sinceMs).max(Comparator.comparingLong(CrashCollector::mtime));
    }

    private static Stream<Path> stream(Path dir, String glob) {
        List<Path> l = new ArrayList<>();
        try (var ds = Files.newDirectoryStream(dir, glob)) {
            for (Path p : ds) l.add(p);
        } catch (IOException ignored) {
        }
        return l.stream();
    }

    private static long mtime(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0;
        }
    }

    /**
     * UTF-8 text; if too long keep the head (crash reports: the cause is at the top) or the tail.
     */
    private static String readText(Path p, int maxChars, boolean head) {
        try {
            long size = Files.size(p);
            long cap = Math.min(size, 3L * maxChars);   // bytes; enough for UTF-8 text of maxChars characters
            byte[] b;
            try (InputStream in = Files.newInputStream(p)) {
                if (!head && size > cap) in.skipNBytes(size - cap);
                b = in.readNBytes((int) cap);
            }
            String t = new String(b, StandardCharsets.UTF_8);
            if (t.length() <= maxChars) return t;
            return head ? t.substring(0, maxChars) : t.substring(t.length() - maxChars);
        } catch (IOException e) {
            return "";
        }
    }

    private static String readGzTail(Path gz, int maxChars) {
        try (InputStream in = new GZIPInputStream(Files.newInputStream(gz))) {
            byte[] b = in.readNBytes((int) MAX_GZ_READ);   // a log larger than that is cut: we keep the tail of what we read
            String t = new String(b, StandardCharsets.UTF_8);
            if (t.length() > maxChars) {
                t = t.substring(t.length() - maxChars);
                int nl = t.indexOf('\n');
                if (nl >= 0 && nl < 4000) t = t.substring(nl + 1);
            }
            return t;
        } catch (IOException e) {
            return "";
        }
    }
}
