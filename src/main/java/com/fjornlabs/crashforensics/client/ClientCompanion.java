package com.fjornlabs.crashforensics.client;

import com.fjornlabs.crashforensics.CrashForensics;
import com.fjornlabs.crashforensics.mc.Chat;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.blaze3d.platform.GlUtil;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DisconnectedScreen;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.network.DisconnectionDetails;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.ModList;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;
import net.neoforged.neoforgespi.language.IModInfo;

import java.io.IOException;
import java.lang.reflect.Field;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * The client companion: remembers whether the last session ended cleanly (heartbeat), and after a crash sends the crash
 * report, hs_err file, log and its own session report to the server's panel API (address and token in
 * config/crashforensics-client.json). At start it also sends the mod list with basic system info (Java, OS, memory, GPU)
 * for the server's mod comparison and "players' systems" alerts, and shows the helper's message after a crash.
 * Only the thin Minecraft glue is here; the logic is in ClientConfig, SessionTracker, CrashCollector, SessionReport,
 * ModListUpload, UploadClient and CrashUploadJob (plain Java). Loaded ONLY on the physical client.
 */
public final class ClientCompanion {
    private static volatile SessionTracker tracker;
    private static volatile String pendingMessage;
    private static volatile boolean showChat = true;

    private ClientCompanion() {
    }

    public static void init(IEventBus modBus) {
        modBus.addListener(ClientCompanion::onClientSetup);
        NeoForge.EVENT_BUS.addListener(ClientCompanion::onShutdown);
        NeoForge.EVENT_BUS.addListener(ClientCompanion::onLogin);
        NeoForge.EVENT_BUS.addListener(ClientCompanion::onLogout);
        NeoForge.EVENT_BUS.addListener(ClientCompanion::onScreen);
    }

    private static void onClientSetup(FMLClientSetupEvent event) {
        event.enqueueWork(ClientCompanion::start);
    }

    private static void start() {
        try {
            Path gameDir = FMLPaths.GAMEDIR.get();
            ClientConfig cfg = ClientConfig.loadOrCreate(FMLPaths.CONFIGDIR.get().resolve("crashforensics-client.json"),
                    m -> CrashForensics.LOGGER.warn("[CrashForensics] {}", m));
            if (!cfg.uploadEnabled) {
                CrashForensics.LOGGER.info("[CrashForensics] client companion is off (uploadEnabled=false in config/crashforensics-client.json)");
                return;
            }
            showChat = cfg.showChatMessage;
            Path stateDir = gameDir.resolve("crash-forensics-client");
            readHelperMessage(stateDir);
            SessionTracker t = new SessionTracker(stateDir);
            SessionTracker.Previous prev = t.begin(System.currentTimeMillis());
            tracker = t;
            writeSessionInfo(stateDir);
            ScheduledExecutorService hb = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread th = new Thread(r, "CrashForensics-Heartbeat");
                th.setDaemon(true);
                return th;
            });
            hb.scheduleWithFixedDelay(() -> t.heartbeat(System.currentTimeMillis()), SessionTracker.HEARTBEAT_SECONDS, SessionTracker.HEARTBEAT_SECONDS, TimeUnit.SECONDS);
            ActionLog.configure(true, cfg.actionMinutes);
            hb.scheduleWithFixedDelay(() -> ActionLog.save(stateDir), 5, 5, TimeUnit.SECONDS);   // still there after a crash
            hb.scheduleWithFixedDelay(ClientCompanion::flushQueue, 3, 3, TimeUnit.MINUTES);   // uploads waiting for the server to come back
            if (!cfg.ready()) {
                CrashForensics.LOGGER.warn("[CrashForensics] client companion: apiUrl or uploadToken is empty, nothing will be sent");
                return;
            }
            String name = Minecraft.getInstance().getUser().getName();
            String uuid = Minecraft.getInstance().getUser().getProfileId().toString();
            uploadCfg = cfg;
            uploadDir = stateDir;
            uploadName = name;
            uploadUuid = uuid;
            sendModList();
            Thread job = new Thread(() -> {
                flushQueue();   // older uploads first
                String msg = CrashUploadJob.run(cfg, gameDir, prev, name, uuid, t, m -> CrashForensics.LOGGER.info("[CrashForensics] {}", m));
                if (msg != null && showChat) pendingMessage = msg;
            }, "CrashForensics-Upload");
            job.setDaemon(true);
            job.start();
            if (cfg.useHelperProcess)
                startHelper(gameDir, FMLPaths.CONFIGDIR.get().resolve("crashforensics-client.json"), stateDir, name, uuid);
        } catch (RuntimeException e) {
            CrashForensics.LOGGER.warn("[CrashForensics] client companion failed to start: {}", e.toString());
        }
    }

    /**
     * Saves Java/OS/memory/JVM arguments and the mod list for our own crash report.
     */
    private static void writeSessionInfo(Path stateDir) {
        JsonObject info = SessionReport.baseInfo();
        try {
            JsonArray mods = new JsonArray();
            for (IModInfo m : ModList.get().getMods()) {
                mods.add(m.getModId() + " " + m.getVersion());
                if (m.getModId().equals("minecraft")) info.addProperty("minecraft", m.getVersion().toString());
                if (m.getModId().equals("neoforge")) info.addProperty("neoforge", m.getVersion().toString());
            }
            info.add("mods", mods);
        } catch (RuntimeException | LinkageError e) {
            CrashForensics.LOGGER.warn("[CrashForensics] could not read the mod list for the session report: {}", e.toString());
        }
        SessionReport.writeInfo(stateDir, info);
    }

    /**
     * Message left by the helper process after it sent a report while the game was closed.
     */
    private static void readHelperMessage(Path stateDir) {
        try {
            Path f = stateDir.resolve("message.txt");
            if (Files.isRegularFile(f)) {
                String m = Files.readString(f).trim();
                Files.deleteIfExists(f);
                if (!m.isEmpty() && showChat) pendingMessage = m;
            }
        } catch (IOException | RuntimeException ignored) {
        }
    }

    /**
     * Starts the separate helper JVM that waits for this game to end and sends the report at once (also when the game is killed).
     */
    private static void startHelper(Path gameDir, Path configFile, Path stateDir, String name, String uuid) {
        try {
            Path ownJar = ownJarPath();
            Path gson = codeSource(Gson.class);
            List<Path> cp = HelperLauncher.classpath(ownJar, System.getProperty("java.class.path"), gson);
            boolean ok = HelperLauncher.launch(HelperLauncher.javaBinary(), cp, ProcessHandle.current().pid(), gameDir, configFile, stateDir, name, uuid, stateDir.resolve("helper.log"));
            CrashForensics.LOGGER.info("[CrashForensics] helper process {} (classpath: {})", ok ? "started" : "NOT started, reports go out at the next game start", cp);
        } catch (RuntimeException e) {
            CrashForensics.LOGGER.warn("[CrashForensics] helper process not started: {}", e.toString());
        }
    }

    /**
     * This mod's jar (for the helper process); falls back to the code source of this class.
     */
    private static Path ownJarPath() {
        try {
            Path p = ModList.get().getModFileById(CrashForensics.MODID).getFile().getFilePath();
            if (p != null && Files.isRegularFile(p)) return p;
        } catch (RuntimeException | LinkageError ignored) {
        }
        return codeSource(ClientCompanion.class);
    }

    private static Path codeSource(Class<?> c) {
        try {
            return Path.of(c.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (URISyntaxException | RuntimeException e) {
            return null;
        }
    }

    private static void onShutdown(GameShuttingDownEvent event) {
        SessionTracker t = tracker;
        if (t != null) t.cleanExit();
    }

    private static volatile ClientConfig uploadCfg;

    /**
     * The upload settings when they are complete (address and token), else null: then bug reports go as a plain chat command.
     */
    public static ClientConfig uploadConfig() {
        return uploadCfg;
    }

    private static volatile Path uploadDir;
    private static volatile String uploadName, uploadUuid;

    /**
     * Sends the mod list (and system info) on its own thread; ModListUpload skips it when nothing changed since the last send.
     */
    private static void sendModList() {
        ClientConfig cfg = uploadCfg;
        if (cfg == null) return;
        Thread modsJob = new Thread(() -> ModListUpload.run(cfg, uploadDir, uploadName, uploadUuid, m -> CrashForensics.LOGGER.info("[CrashForensics] {}", m)), "CrashForensics-Mods");
        modsJob.setDaemon(true);
        modsJob.start();
    }

    /**
     * The GPU name for the server's "players' systems" statistics. Read on the render thread once the game has joined a
     * server (graphics are certainly up by then); stored in session-info.json, and the mod list is re-sent once if it is new.
     */
    private static void recordGpu() {
        Path dir = uploadDir;
        if (dir == null) return;
        try {
            String gpu = GlUtil.getRenderer();
            if (gpu.isBlank()) return;
            if (SessionReport.putInfo(dir, "gpu", gpu.length() > 120 ? gpu.substring(0, 120) : gpu)) sendModList();
        } catch (RuntimeException | LinkageError e) {
            CrashForensics.LOGGER.debug("[CrashForensics] GPU name not available: {}", e.toString());
        }
    }

    // ---------------------------------------------------------------- the upload queue and lost connections

    /**
     * Sends what waits in the queue (any thread; at most one sender at a time). Tells the player when something went out.
     */
    private static void flushQueue() {
        ClientConfig cfg = uploadCfg;
        Path dir = uploadDir;
        if (cfg == null || dir == null) return;
        try {
            UploadQueue q = new UploadQueue(dir);
            if (q.size() == 0) return;
            UploadQueue.Flushed f = q.flush(cfg, m -> CrashForensics.LOGGER.info("[CrashForensics] {}", m));
            if (f == null || f.codes().isEmpty() || !showChat) return;
            String msg = "A saved crash report was sent to the server staff now that the server is reachable. Incident ID" + (f.codes().size() == 1 ? " " : "s ") + String.join(", ", f.codes()) + ".";
            Minecraft mc = Minecraft.getInstance();
            mc.execute(() -> {
                if (mc.player != null) mc.player.displayClientMessage(Chat.line(Chat.Tone.OK, msg), false);
                else pendingMessage = msg;
            });
        } catch (RuntimeException | LinkageError e) {
            CrashForensics.LOGGER.debug("[CrashForensics] queue not sent: {}", e.toString());
        }
    }

    private static volatile long joinedMs, leftMs, lastDisconnectUploadMs;
    private static volatile String joinedServer = "";

    private static void onLogout(ClientPlayerNetworkEvent.LoggingOut event) {
        leftMs = System.currentTimeMillis();
    }

    /**
     * The "connection lost" screen after being in a game (not a failed connection attempt, not a normal quit, which shows
     * no such screen): sends the log of that session, or queues it while the server is down (it crashed?). The server
     * keeps it only next to a matching incident (the player's disconnect, a server crash, a mass disconnect...).
     */
    private static void onScreen(ScreenEvent.Opening event) {
        if (!(event.getNewScreen() instanceof DisconnectedScreen ds)) return;
        long now = System.currentTimeMillis(), joined = joinedMs;
        ClientConfig cfg = uploadCfg;
        Path dir = uploadDir;
        if (joined <= 0 || cfg == null || dir == null || !cfg.uploadOnDisconnect) return;
        if (leftMs > 0 && leftMs >= joined && now - leftMs > 30_000)
            return;   // this screen belongs to a later connection attempt
        joinedMs = 0;
        if (now - lastDisconnectUploadMs < 2 * 60_000L) return;
        lastDisconnectUploadMs = now;
        String reason = disconnectReason(ds);
        String server = joinedServer, name = uploadName, uuid = uploadUuid;
        Path gameDir = FMLPaths.GAMEDIR.get();
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(2000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }   // let the log catch up
            Consumer<String> log = m -> CrashForensics.LOGGER.info("[CrashForensics] {}", m);
            CrashCollector.File f = CrashCollector.liveLog(gameDir, cfg.maxUploadKb * 1000);
            if (f == null) return;
            CrashCollector.File actions = ActionLog.current();
            JsonObject body = UploadClient.body(cfg, name, uuid, now, server, actions == null ? List.of(f) : List.of(f, actions));
            body.addProperty("kind", "disconnect");
            body.addProperty("sessionStartMs", joined);
            if (!reason.isEmpty())
                body.addProperty("reason", reason.length() > 300 ? reason.substring(0, 300) : reason);
            UploadClient.Result r = UploadClient.send(cfg, UploadClient.endpoint(cfg.apiUrl), body);
            if (r.ok()) log.accept("log of the lost connection sent: " + r.message());
            else if (UploadClient.transientFailure(r.status())) new UploadQueue(dir).add(body, "disconnect", log);
            else log.accept("log of the lost connection not sent: " + r.message());
        }, "CrashForensics-Disconnect");
        t.setDaemon(true);
        t.start();
    }

    /**
     * The reason shown on the disconnect screen ("Timed out", "Connection reset"...), as plain text; "" when unknown.
     */
    private static String disconnectReason(DisconnectedScreen ds) {
        try {
            for (Field f : ds.getClass().getDeclaredFields()) {
                if (f.getType() != DisconnectionDetails.class) continue;
                f.setAccessible(true);
                Object d = f.get(ds);
                if (d instanceof DisconnectionDetails dd) return dd.reason().getString().strip();
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            // no reason then; the log has it anyway
        }
        return ds.getTitle().getString().strip();
    }

    private static void onLogin(ClientPlayerNetworkEvent.LoggingIn event) {
        joinedMs = System.currentTimeMillis();
        ServerData jsd = Minecraft.getInstance().getCurrentServer();
        joinedServer = jsd == null ? "" : jsd.ip;
        Thread q = new Thread(ClientCompanion::flushQueue, "CrashForensics-Queue");   // a server we can join is up: send what waits
        q.setDaemon(true);
        q.start();
        recordGpu();
        SessionTracker t = tracker;
        if (t != null) {
            ServerData sd = Minecraft.getInstance().getCurrentServer();
            t.setServer(sd == null ? "" : sd.ip);
        }
        String m = pendingMessage;
        if (m != null) {
            pendingMessage = null;
            event.getPlayer().displayClientMessage(Chat.line(Chat.Tone.INFO, m), false);
        }
    }
}
