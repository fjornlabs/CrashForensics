package com.fjornlabs.crashforensics.client;

import java.awt.*;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The helper process (like Crash Assistant's): started by the game as a separate JVM, it waits for the game process to exit,
 * checks whether the game ended cleanly (the marker is deleted on a clean exit) and, if not, uploads the report right away.
 * Arguments: --parent PID --game-dir DIR --config FILE --state-dir DIR --name NAME [--uuid UUID]
 * It writes message.txt in the state dir so the game can tell the player what was sent at the next start.
 */
public final class Watcher {
    private Watcher() {
    }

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
            Consumer<String> out = msg -> {
                String l = Instant.now() + " " + msg;
                if (logPath != null) {
                    try {
                        Files.writeString(Path.of(logPath), l + "\n", StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
                    } catch (IOException ignored) {
                    }
                } else System.out.println(l);
            };
            out.accept("helper started, watching pid " + pid);
            ReportPrompt prompt = GraphicsEnvironment.isHeadless() ? null : new ReportWindow();
            if (prompt == null) out.accept("no screen available: the incident ID is only shown in game");
            int code = run(pid, gameDir, stateDir, configFile, name, uuid, 3000, out, prompt);
            out.accept("helper finished with code " + code);
            System.exit(code);
        } catch (RuntimeException e) {
            System.out.println("watcher failed to start: " + e);
            System.exit(2);
        }
    }

    /**
     * Same as the full version without any window (used by tests and when no screen is available).
     */
    public static int run(long parentPid, Path gameDir, Path stateDir, Path configFile, String name, String uuid, long settleMs, Consumer<String> log) {
        return run(parentPid, gameDir, stateDir, configFile, name, uuid, settleMs, log, null);
    }

    /**
     * Testable core. Returns 0 when done (including "nothing to do"), 1 when the upload
     * failed and will be retried at the next start. prompt = the "Report sent" window with the incident ID (null = no window).
     */
    public static int run(long parentPid, Path gameDir, Path stateDir, Path configFile, String name, String uuid, long settleMs,
                          Consumer<String> log, ReportPrompt prompt) {
        if (parentPid > 0) {
            ProcessHandle.of(parentPid).ifPresent(h -> {
                log.accept("waiting for the game (pid " + parentPid + ") to end");
                h.onExit().join();
            });
        }
        try {
            Thread.sleep(Math.max(0, settleMs));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }   // let the game finish writing its files
        SessionTracker tracker = new SessionTracker(stateDir);
        SessionTracker.Previous prev = tracker.peek();
        if (!prev.unclean()) {
            log.accept("the game ended cleanly, nothing to send");
            return 0;
        }
        ClientConfig cfg = ClientConfig.loadOrCreate(configFile, log);
        CrashUploadJob.Prepared p = CrashUploadJob.prepare(cfg, gameDir, prev, log, true);
        if (p == null) return cfg.ready() ? 1 : 0;
        List<CrashCollector.File> chosen = p.files();
        String msg = CrashUploadJob.send(cfg, prev, name, uuid, tracker, p, chosen, log);
        boolean sent = msg != null && msg.startsWith("Your last crash report was sent");
        boolean queued = msg != null && msg.startsWith(CrashUploadJob.QUEUED_PREFIX);
        if (sent || queued)
            tracker.clearIf(prev.startMs());   // before the message file, so anything that sees the message sees a cleared marker
        if (msg != null) try {
            Files.writeString(stateDir.resolve("message.txt"), msg + "\n", StandardCharsets.UTF_8);
        } catch (IOException ignored) {
        }
        if (sent && prompt != null && !CrashUploadJob.lastCode.isEmpty()) {
            try {
                prompt.sent(CrashUploadJob.lastCode, destination(cfg));
            } catch (RuntimeException | LinkageError ignored) {
            }
        }
        return sent || queued ? 0 : 1;
    }

    private static String destination(ClientConfig cfg) {
        try {
            String h = URI.create(cfg.apiUrl.strip()).getHost();
            return h == null || h.isBlank() ? "the server" : h;
        } catch (RuntimeException e) {
            return "the server";
        }
    }
}
