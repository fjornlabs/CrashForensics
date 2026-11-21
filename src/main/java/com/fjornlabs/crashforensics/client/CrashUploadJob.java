package com.fjornlabs.crashforensics.client;

import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * What runs once at game start: if the previous session crashed, collect its files and upload them. Returns a one-line
 * message for the player (or null when nothing was sent and nothing needs saying). Never throws. No Minecraft classes.
 */
public final class CrashUploadJob {
    private CrashUploadJob() {}

    public static String run(ClientConfig cfg, Path gameDir, SessionTracker.Previous prev, String playerName, String uuid,
                             SessionTracker tracker, Consumer<String> log) {
        return run(cfg, gameDir, prev, playerName, uuid, tracker, log, false);
    }

    public record Prepared(java.util.List<CrashCollector.File> files, long crashTimeMs, String key, boolean hasCrashFile) {}

    /** Collects everything that would be sent (including our own session report). Null (with the reason logged) when there is nothing to send. */
    public static Prepared prepare(ClientConfig cfg, Path gameDir, SessionTracker.Previous prev, Consumer<String> log, boolean afterCrash) {
        try {
            if (!cfg.ready()) { log.accept("nothing sent: uploadEnabled is false or apiUrl/uploadToken is empty in the client config"); return null; }
            if (prev.startMs() <= 0) { log.accept("nothing sent: no start time recorded for the session (marker unreadable)"); return null; }
            CrashCollector.Collected c = CrashCollector.collect(gameDir, prev.startMs(), prev.lastAliveMs(), cfg.maxUploadKb * 1000L, afterCrash);
            log.accept("collected " + c.files().size() + " file(s) from " + gameDir + ", crash file found: " + c.hasCrashFile() + ", marker unclean: " + prev.unclean());
            boolean evidence = c.hasCrashFile() || (prev.unclean() && cfg.uploadWithoutCrashFile && !c.files().isEmpty());
            if (!evidence) { log.accept("nothing sent: no crash report/hs_err found and no usable log (uploadWithoutCrashFile=" + cfg.uploadWithoutCrashFile + ")"); return null; }
            if (c.key().equals(prev.lastUploadedKey())) { log.accept("nothing sent: this crash was already uploaded (" + c.key() + ")"); return null; }
            if (c.files().isEmpty()) { log.accept("nothing sent: no files to upload"); return null; }
            java.util.List<CrashCollector.File> files = new java.util.ArrayList<>(c.files());
            if (prev.unclean()) {
                String rep = SessionReport.build(gameDir.resolve("crash-forensics-client"), prev, c.hasCrashFile(), System.currentTimeMillis());
                if (rep != null) files.add(0, new CrashCollector.File("session-report.txt", "other", com.fjornlabs.crashforensics.incident.ClientUploads.redact(rep)));
            }
            return new Prepared(files, c.crashTimeMs(), c.key(), c.hasCrashFile());
        } catch (RuntimeException e) {
            log.accept("crash upload skipped: " + e.getClass().getSimpleName());
            return null;
        }
    }

    /** Uploads the chosen files. Same return values as run(). */
    public static String send(ClientConfig cfg, SessionTracker.Previous prev, String playerName, String uuid, SessionTracker tracker,
                              Prepared p, java.util.List<CrashCollector.File> files, Consumer<String> log) {
        try {
            UploadClient.Result r = UploadClient.upload(cfg, playerName, uuid, p.crashTimeMs(), prev.server(), files);
            if (r.ok()) {
                tracker.markUploaded(p.key());
                log.accept("crash data sent to the server (" + files.size() + " file(s)): " + r.message());
                return "Your last crash report was sent to the server staff (" + files.size() + " file(s), personal details removed).";
            }
            log.accept("crash data could not be sent: " + r.message());
            if (r.status() == 401) return "Crash data was not sent: the upload token in config/crashforensics-client.json is wrong.";
            return null;
        } catch (RuntimeException e) {
            log.accept("crash upload skipped: " + e.getClass().getSimpleName());
            return null;
        }
    }

    /** afterCrash = running in the helper process right after the game died (the live latest.log is the crashed one). */
    public static String run(ClientConfig cfg, Path gameDir, SessionTracker.Previous prev, String playerName, String uuid,
                             SessionTracker tracker, Consumer<String> log, boolean afterCrash) {
        Prepared p = prepare(cfg, gameDir, prev, log, afterCrash);
        return p == null ? null : send(cfg, prev, playerName, uuid, tracker, p, p.files(), log);
    }
}
