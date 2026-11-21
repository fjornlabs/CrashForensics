package com.fjornlabs.crashforensics.client;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;

/**
 * The helper process (like Crash Assistant's): started by the game as a separate JVM, it waits for the game process to exit,
 * checks whether the game ended cleanly (the marker is deleted on a clean exit) and, if not, uploads the report right away.
 * No Minecraft classes, no GUI. Arguments: --parent PID --game-dir DIR --config FILE --state-dir DIR --name NAME [--uuid UUID]
 * It writes message.txt in the state dir so the game can tell the player what was sent at the next start.
 */
public final class Watcher {
    private Watcher() {}

    public static void main(String[] args) {
        Map<String, String> a = new HashMap<>();
        for (int i = 0; i + 1 < args.length; i += 2) a.put(args[i], args[i + 1]);
        try {
            long pid = Long.parseLong(a.getOrDefault("--parent", "0"));
            Path gameDir = Path.of(a.get("--game-dir"));
            Path stateDir = Path.of(a.get("--state-dir"));
            Path configFile = Path.of(a.get("--config"));
            String name = a.getOrDefault("--name", "");
            String uuid = a.getOrDefault("--uuid", "");
            String logPath = a.get("--log");
            java.util.function.Consumer<String> out = msg -> {
                String l = java.time.Instant.now() + " " + msg;
                if (logPath != null) { try { Files.writeString(Path.of(logPath), l + "\n", StandardCharsets.UTF_8, java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND); } catch (IOException ignored) { } }
                else System.out.println(l);
            };
            out.accept("helper started, watching pid " + pid);
            ReportPrompt prompt = java.awt.GraphicsEnvironment.isHeadless() ? null : new ReportWindow();
            if (prompt == null) out.accept("no screen available: reports are sent without asking");
            int code = run(pid, gameDir, stateDir, configFile, name, uuid, 3000, out, prompt);
            out.accept("helper finished with code " + code);
            System.exit(code);
        } catch (RuntimeException e) {
            System.out.println("watcher failed to start: " + e);
            System.exit(2);
        }
    }

    /** Same as the full version without any window (used by tests and when no screen is available). */
    public static int run(long parentPid, Path gameDir, Path stateDir, Path configFile, String name, String uuid, long settleMs, java.util.function.Consumer<String> log) {
        return run(parentPid, gameDir, stateDir, configFile, name, uuid, settleMs, log, null);
    }

    /**
     * Testable core. Returns 0 when done (including "nothing to do" and "the player chose not to send"), 1 when the upload
     * failed and will be retried at the next start. prompt = the window that asks the player first (null = send without asking).
     */
    public static int run(long parentPid, Path gameDir, Path stateDir, Path configFile, String name, String uuid, long settleMs,
                          java.util.function.Consumer<String> log, ReportPrompt prompt) {
        if (parentPid > 0) {
            ProcessHandle.of(parentPid).ifPresent(h -> {
                log.accept("waiting for the game (pid " + parentPid + ") to end");
                h.onExit().join();
            });
        }
        try { Thread.sleep(Math.max(0, settleMs)); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }   // let the game finish writing its files
        SessionTracker tracker = new SessionTracker(stateDir);
        SessionTracker.Previous prev = tracker.peek();
        if (!prev.unclean()) { log.accept("the game ended cleanly, nothing to send"); return 0; }
        ClientConfig cfg = ClientConfig.loadOrCreate(configFile, log);
        CrashUploadJob.Prepared p = CrashUploadJob.prepare(cfg, gameDir, prev, log, true);
        if (p == null) return cfg.ready() ? 1 : 0;
        java.util.List<CrashCollector.File> chosen = p.files();
        if (cfg.askBeforeSending && prompt != null) {
            Path lock = stateDir.resolve("prompt.lock");
            try { Files.writeString(lock, Long.toString(System.currentTimeMillis())); } catch (IOException ignored) { }
            ReportPrompt.Decision d;
            try {
                d = prompt.ask(new ReportPrompt.Request(name, prev.server(), prev.lastAliveMs() > prev.startMs() ? (prev.lastAliveMs() - prev.startMs()) / 1000 : 0, destination(cfg), p.files()));
            } finally {
                try { Files.deleteIfExists(lock); } catch (IOException ignored) { }
            }
            if (d == null) {
                log.accept("no window could be shown, sending as configured");
            } else if (!d.send() || d.chosen().isEmpty()) {
                log.accept("the player chose not to send the report");
                tracker.markUploaded(p.key());
                tracker.clearIf(prev.startMs());
                return 0;
            } else {
                chosen = p.files().stream().filter(f -> d.chosen().contains(f.name())).toList();
                log.accept("the player chose to send " + chosen.size() + " of " + p.files().size() + " file(s)");
                if (d.always()) {
                    cfg.askBeforeSending = false;
                    log.accept(cfg.save(configFile) ? "askBeforeSending turned off in the client config" : "could not save the client config");
                }
            }
        }
        String msg = CrashUploadJob.send(cfg, prev, name, uuid, tracker, p, chosen, log);
        boolean sent = msg != null && msg.startsWith("Your last crash report was sent");
        if (sent) tracker.clearIf(prev.startMs());   // before the message file, so anything that sees the message sees a cleared marker
        if (msg != null) try { Files.writeString(stateDir.resolve("message.txt"), msg + "\n", StandardCharsets.UTF_8); } catch (IOException ignored) { }
        return sent ? 0 : 1;
    }

    private static String destination(ClientConfig cfg) {
        try { String h = java.net.URI.create(cfg.apiUrl.strip()).getHost(); return h == null || h.isBlank() ? "the server" : h; } catch (RuntimeException e) { return "the server"; }
    }
}
