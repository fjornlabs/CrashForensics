package com.fjornlabs.crashforensics.client;

import com.fjornlabs.crashforensics.CrashForensics;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.network.chat.Component;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.event.lifecycle.FMLClientSetupEvent;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.ClientPlayerNetworkEvent;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.GameShuttingDownEvent;

import java.nio.file.Path;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Client side of M5: remembers whether the last session ended cleanly and, if it crashed, sends the crash report, hs_err
 * file and the old log to the server's panel API (address and token in config/crashforensics-client.json).
 * Only the thin Minecraft glue is here; the logic is in ClientConfig, SessionTracker, CrashCollector, UploadClient and
 * CrashUploadJob (plain Java, tested outside the game). Loaded ONLY on the physical client.
 *
 * VERIFY against the 1.21.1 MDK if the compiler complains: FMLClientSetupEvent, GameShuttingDownEvent,
 * ClientPlayerNetworkEvent.LoggingIn#getPlayer, Minecraft#getUser (getName, getProfileId), Minecraft#getCurrentServer (ServerData#ip).
 */
public final class ClientCompanion {
    private static volatile SessionTracker tracker;
    private static volatile String pendingMessage;
    private static volatile boolean showChat = true;

    private ClientCompanion() {}

    public static void init(IEventBus modBus) {
        modBus.addListener(ClientCompanion::onClientSetup);
        NeoForge.EVENT_BUS.addListener(ClientCompanion::onShutdown);
        NeoForge.EVENT_BUS.addListener(ClientCompanion::onLogin);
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
            if (!cfg.ready()) {
                CrashForensics.LOGGER.warn("[CrashForensics] client companion: apiUrl or uploadToken is empty, nothing will be sent");
                return;
            }
            String name = Minecraft.getInstance().getUser().getName();
            String uuid = Minecraft.getInstance().getUser().getProfileId().toString();
            Thread modsJob = new Thread(() -> ModListUpload.run(cfg, stateDir, name, uuid, m -> CrashForensics.LOGGER.info("[CrashForensics] {}", m)), "CrashForensics-Mods");
            modsJob.setDaemon(true);
            modsJob.start();
            if (promptOpen(stateDir)) {
                CrashForensics.LOGGER.info("[CrashForensics] the crash report window of the previous session is still open; the report is left to it");
            } else {
                Thread job = new Thread(() -> {
                    String msg = CrashUploadJob.run(cfg, gameDir, prev, name, uuid, t, m -> CrashForensics.LOGGER.info("[CrashForensics] {}", m));
                    if (msg != null && showChat) pendingMessage = msg;
                }, "CrashForensics-Upload");
                job.setDaemon(true);
                job.start();
            }
            if (cfg.useHelperProcess) startHelper(gameDir, FMLPaths.CONFIGDIR.get().resolve("crashforensics-client.json"), stateDir, name, uuid);
        } catch (RuntimeException e) {
            CrashForensics.LOGGER.warn("[CrashForensics] client companion failed to start: {}", e.toString());
        }
    }

    /** Saves Java/OS/memory/JVM arguments and the mod list for our own crash report. VERIFY: IModInfo#getModId/getVersion in 21.1. */
    private static void writeSessionInfo(Path stateDir) {
        com.google.gson.JsonObject info = SessionReport.baseInfo();
        try {
            com.google.gson.JsonArray mods = new com.google.gson.JsonArray();
            for (net.neoforged.neoforgespi.language.IModInfo m : net.neoforged.fml.ModList.get().getMods()) {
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

    /** The helper process of the previous session is showing its window right now (prompt.lock younger than 30 minutes). */
    private static boolean promptOpen(Path stateDir) {
        try {
            Path lock = stateDir.resolve("prompt.lock");
            return java.nio.file.Files.isRegularFile(lock) && System.currentTimeMillis() - java.nio.file.Files.getLastModifiedTime(lock).toMillis() < 30 * 60_000L;
        } catch (java.io.IOException | RuntimeException e) { return false; }
    }

    /** Message left by the helper process after it sent a report while the game was closed. */
    private static void readHelperMessage(Path stateDir) {
        try {
            Path f = stateDir.resolve("message.txt");
            if (java.nio.file.Files.isRegularFile(f)) {
                String m = java.nio.file.Files.readString(f).trim();
                java.nio.file.Files.deleteIfExists(f);
                if (!m.isEmpty() && showChat) pendingMessage = m;
            }
        } catch (java.io.IOException | RuntimeException ignored) { }
    }

    /** Starts the separate helper JVM that waits for this game to end and sends the report at once (also when the game is killed). */
    private static void startHelper(Path gameDir, Path configFile, Path stateDir, String name, String uuid) {
        try {
            Path ownJar = ownJarPath();
            Path gson = codeSource(com.google.gson.Gson.class);
            java.util.List<Path> cp = HelperLauncher.classpath(ownJar, System.getProperty("java.class.path"), gson);
            boolean ok = HelperLauncher.launch(HelperLauncher.javaBinary(), cp, ProcessHandle.current().pid(), gameDir, configFile, stateDir, name, uuid, stateDir.resolve("helper.log"));
            CrashForensics.LOGGER.info("[CrashForensics] helper process {} (classpath: {})", ok ? "started" : "NOT started, reports go out at the next game start", cp);
        } catch (RuntimeException e) {
            CrashForensics.LOGGER.warn("[CrashForensics] helper process not started: {}", e.toString());
        }
    }

    /** VERIFY: the mod file path API in NeoForge 21.1; the code-source fallback works for a normal jar. */
    private static Path ownJarPath() {
        try {
            Path p = net.neoforged.fml.ModList.get().getModFileById(CrashForensics.MODID).getFile().getFilePath();
            if (p != null && java.nio.file.Files.isRegularFile(p)) return p;
        } catch (RuntimeException | LinkageError ignored) { }
        return codeSource(ClientCompanion.class);
    }

    private static Path codeSource(Class<?> c) {
        try {
            return Path.of(c.getProtectionDomain().getCodeSource().getLocation().toURI());
        } catch (java.net.URISyntaxException | RuntimeException e) {
            return null;
        }
    }

    private static void onShutdown(GameShuttingDownEvent event) {
        SessionTracker t = tracker;
        if (t != null) t.cleanExit();
    }

    private static void onLogin(ClientPlayerNetworkEvent.LoggingIn event) {
        SessionTracker t = tracker;
        if (t != null) {
            ServerData sd = Minecraft.getInstance().getCurrentServer();
            t.setServer(sd == null ? "" : sd.ip);
        }
        String m = pendingMessage;
        if (m != null) {
            pendingMessage = null;
            event.getPlayer().displayClientMessage(Component.literal("[Crash Forensics] " + m), false);
        }
    }
}
