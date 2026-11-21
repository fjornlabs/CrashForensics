package com.fjornlabs.crashforensics.mc;

import com.fjornlabs.crashforensics.CrashForensics;
import com.fjornlabs.crashforensics.analyzer.RulesFile;
import com.fjornlabs.crashforensics.incident.IncidentService;
import com.fjornlabs.crashforensics.incident.IncidentStore;
import com.fjornlabs.crashforensics.incident.LogFetcher;
import com.fjornlabs.crashforensics.incident.ServerCrashes;
import com.fjornlabs.crashforensics.command.ForensicsCommands;
import com.fjornlabs.crashforensics.command.ForensicsServices;
import com.fjornlabs.crashforensics.core.DiscordSettings;
import com.fjornlabs.crashforensics.incident.DiscordService;
import com.fjornlabs.crashforensics.core.DisconnectFeed;
import com.fjornlabs.crashforensics.core.DisconnectParser;
import com.fjornlabs.crashforensics.core.ControlStore;
import com.fjornlabs.crashforensics.core.ForensicsConfig;
import com.fjornlabs.crashforensics.core.IncidentBuilder;
import com.fjornlabs.crashforensics.core.IncidentWriter;
import com.fjornlabs.crashforensics.core.PlayerTrail;
import com.fjornlabs.crashforensics.core.IncidentView;
import com.fjornlabs.crashforensics.panel.PanelHost;
import com.fjornlabs.crashforensics.panel.PanelServer;
import com.fjornlabs.crashforensics.panel.LinkStore;
import com.fjornlabs.crashforensics.core.SuspectsRunner;
import com.fjornlabs.crashforensics.log.DisconnectAppender;
import com.google.gson.JsonObject;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.ChunkWatchEvent;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;

/**
 * All game-facing logic. Everything here runs on the server thread. The Log4j appender only
 * enqueues strings; this class turns queued disconnects into incident files at the end of a tick.
 */
public final class ForensicsEvents {
    private static final int DRAIN_PER_TICK = 5;
    private static final long CLOSED_MATCH_SLACK_MS = 3_000;

    private MinecraftServer server;
    private ForensicsConfig cfg;
    private DisconnectFeed feed;
    private IncidentWriter writer;
    private IncidentStore incidentStore;
    private IncidentService incidentService;
    private long lastRetentionMs;
    private com.fjornlabs.crashforensics.core.ServerStats stats;
    private com.fjornlabs.crashforensics.incident.ModInventory modInventory;
    private int statsSinceSave;
    private DisconnectAppender appender;
    private boolean hookChecked;
    private Path root;
    private volatile String suspectsText = "No analysis yet.";
    // Writer-thread-only state for the report and alerts.
    private boolean suspectBaselineDone;
    private final java.util.Map<String, Integer> alertedSuspects = new java.util.LinkedHashMap<>() {
        @Override protected boolean removeEldestEntry(java.util.Map.Entry<String, Integer> eldest) { return size() > 200; }
    };
    private volatile DiscordService discord;
    // Panel: everything below is either an immutable snapshot (volatile) or a queue the server thread drains.
    private PanelServer panel;
    private volatile PanelHost.Live liveState = new PanelHost.Live(0L, 0.0, List.of());
    private volatile String suspectsJson = "";
    private volatile com.fjornlabs.crashforensics.incident.SuspectBoard suspectBoard;
    private volatile List<IncidentView> incidentViews = List.of();
    private long runStartMs;
    private record QueuedAction(java.util.UUID player, String command) {}
    private final java.util.concurrent.ConcurrentLinkedQueue<QueuedAction> panelCommands = new java.util.concurrent.ConcurrentLinkedQueue<>();
    private LinkStore links;
    private StaffCheck staffCheck;
    private static final int PANEL_COMMAND_QUEUE_CAP = 20;
    private static final long MIN_SESSION_FOR_CONTROL_MS = 30_000;

    private final Map<UUID, PlayerTrail> live = new ConcurrentHashMap<>();
    private final Map<String, PlayerTrail> liveByName = new ConcurrentHashMap<>();
    /** Trails of players who just logged out, so a disconnect logged just before the logout still finds its trail. */
    private final Map<String, PlayerTrail> closedByName = Collections.synchronizedMap(
            new LinkedHashMap<String, PlayerTrail>() {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, PlayerTrail> e) {
                    return size() > 64;
                }
            });

    @SubscribeEvent
    public void onServerStarting(ServerStartingEvent e) {
        server = e.getServer();
        Path dir = FMLPaths.GAMEDIR.get().resolve("crash-forensics");
        root = dir;
        cfg = ForensicsConfig.loadOrCreate(dir.resolve("config.json"), s -> CrashForensics.LOGGER.warn("[CrashForensics] {}", s));
        if (!cfg.enabled) {
            CrashForensics.LOGGER.info("[CrashForensics] disabled in config.json");
            return;
        }
        feed = new DisconnectFeed(cfg, s -> CrashForensics.LOGGER.warn("[CrashForensics] {}", s));
        java.util.function.Consumer<String> warn = s -> CrashForensics.LOGGER.warn("[CrashForensics] {}", s);
        incidentStore = new IncidentStore(dir.resolve("incidents"), warn);
        incidentService = new IncidentService(incidentStore, dir.resolve("rules.json"), FMLPaths.GAMEDIR.get(), () -> suspectsJson,
                System::currentTimeMillis, warn, new LogFetcher());
        stats = new com.fjornlabs.crashforensics.core.ServerStats(dir.resolve("stats.json"), cfg.statsHistoryHours, warn);
        stats.load(System.currentTimeMillis());
        modInventory = new com.fjornlabs.crashforensics.incident.ModInventory(dir.resolve("mod-rules.json"), dir.resolve("client-mods.json"), warn);
        modInventory.load();
        modInventory.ensureRulesFile();
        modInventory.setServerMods(serverModList());
        incidentService.setModInventory(modInventory);
        incidentService.setFixStore(new com.fjornlabs.crashforensics.incident.FixStore(dir.resolve("fixes.json"), warn));
        suspectBoard = new com.fjornlabs.crashforensics.incident.SuspectBoard(dir.resolve("dismissed-suspects.json"), System::currentTimeMillis, warn);
        writer = new IncidentWriter(incidentStore, cfg, incidentService::rebuildReport, warn);
        try {
            appender = DisconnectAppender.install(feed);
            CrashForensics.LOGGER.info("[CrashForensics] active; incidents go to {}", dir.resolve("incidents"));
            DiscordSettings ds = DiscordSettings.loadOrCreate(dir, cfg, m -> CrashForensics.LOGGER.warn("[CrashForensics] {}", m));
            discord = new DiscordService(dir, incidentService, ds, new DiscordHost(), m -> CrashForensics.LOGGER.warn("[CrashForensics] {}", m));
            CrashForensics.LOGGER.info("[CrashForensics] {} (the bot token is never logged; settings in crash-forensics/discord.json, /forensics discord reload after editing)", discord.statusLine());
            startPanel();
            // Server crashes: what did the last run leave behind? Read the marker before this run overwrites it.
            ServerCrashes.Previous prevRun = ServerCrashes.readMarker(dir);
            runStartMs = System.currentTimeMillis();
            ServerCrashes.writeMarker(dir, runStartMs, runStartMs, List.of(), -1);
            if (cfg.serverCrashIncidents) {
                long startedAt = runStartMs;
                writer.execute(() -> {
                    List<String> crashes = ServerCrashes.check(FMLPaths.GAMEDIR.get(), dir, incidentStore, incidentService, prevRun,
                            cfg.serverUncleanStopIncidents, startedAt, m -> CrashForensics.LOGGER.info("[CrashForensics] {}", m));
                    DiscordService d = discord;
                    if (d != null) crashes.forEach(d::touch);
                });
            }
            writer.execute(() -> {
                int moved = incidentService.migrateSessionLogs();
                if (moved > 0) CrashForensics.LOGGER.info("[CrashForensics] moved {} old session report log(s) into the incidents' Game session section", moved);
            });
            writer.execute(this::refreshSuspects);
            try {
                RulesFile.ensure(dir);
            } catch (java.io.IOException io) {
                CrashForensics.LOGGER.warn("[CrashForensics] could not create rules.json: {}", io.getMessage());
            }
            writer.execute(writer::prune);
            CrashForensics.LOGGER.info("[CrashForensics] analysis is done in the panel (Analyze tab, or on an incident); staff rules: {}", dir.resolve("rules.json"));
        } catch (RuntimeException | LinkageError ex) {
            CrashForensics.LOGGER.error("[CrashForensics] could not install the log hook; no incidents will be recorded", ex);
            feed = null;
        }
    }

    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent e) {
        if (feed == null) return;
        processPending(Integer.MAX_VALUE);
        if (appender != null) appender.uninstall();
        if (panel != null) { panel.stop(); panel = null; }
        if (links != null) links.shutdown();
        writer.close();
        // Clean stop: nothing to report at the next start. A crash also ends here, so keep the marker then (it says who was online).
        if (!ServerCrashes.crashReportSince(FMLPaths.GAMEDIR.get(), runStartMs)) ServerCrashes.clearMarker(root);
        if (stats != null) stats.save();
        DiscordService dn = discord;
        if (dn != null) { CrashForensics.LOGGER.info("[CrashForensics] {}", dn.statusLine()); dn.close(); discord = null; }
        CrashForensics.LOGGER.info("[CrashForensics] session summary: {}", feed.statsLine());
        feed = null;
    }

    @SubscribeEvent
    public void onLogin(PlayerEvent.PlayerLoggedInEvent e) {
        if (feed == null || !(e.getEntity() instanceof ServerPlayer p)) return;
        PlayerTrail t = new PlayerTrail(p.getGameProfile().getName(), p.getUUID().toString(),
                System.currentTimeMillis(), cfg.trailPositionEntries, cfg.trailChunkEntries);
        live.put(p.getUUID(), t);
        liveByName.put(key(t.name()), t);
        sample(p, t);
        if (cfg.playerFixMessages) tellKnownFix(p.getUUID(), t.name());
    }

    /**
     * Server thread: queue the lookup. Writer thread: find the player's newest recent incident and a fix staff marked "tell
     * players". Server thread again: send it, if the player is still online. Never blocks the server thread on file IO.
     */
    /** The newest incident of this player since fromMs, or null. Matches by UUID or name. */
    private IncidentView newestIncidentOf(String uuid, String name, long fromMs) {
        IncidentView newest = null;
        for (IncidentView v : incidentViews) {
            boolean same = (v.uuid() != null && !v.uuid().isEmpty() && v.uuid().equalsIgnoreCase(uuid)) || (v.name() != null && v.name().equalsIgnoreCase(name));
            if (same && v.timeMs() >= fromMs && (newest == null || v.timeMs() > newest.timeMs())) newest = v;
        }
        return newest;
    }

    private final java.util.Map<java.util.UUID, Long> lastCrashAsked = new java.util.concurrent.ConcurrentHashMap<>();

    /** Server thread: /lastcrash. At most once per 10 s per player; the lookup runs on the writer thread. */
    private void lastCrash(ServerPlayer p) {
        MinecraftServer srv = server;
        IncidentService svc = incidentService;
        if (srv == null || svc == null || writer == null) return;
        java.util.UUID uuid = p.getUUID();
        String name = p.getGameProfile().getName();
        long now = System.currentTimeMillis();
        Long before = lastCrashAsked.get(uuid);
        if (before != null && now - before < 10_000) { p.sendSystemMessage(Component.literal("Please wait a few seconds before asking again.")); return; }
        lastCrashAsked.put(uuid, now);
        if (lastCrashAsked.size() > 1000) lastCrashAsked.clear();
        int days = cfg.suspectWindowDays;
        writer.execute(() -> {
            IncidentView v = newestIncidentOf(uuid.toString(), name, now - days * 86_400_000L);
            java.util.List<String> lines = v == null ? java.util.List.of("No crash recorded for you in the last " + days + " days.") : svc.lastCrashLines(v.id());
            srv.execute(() -> {
                ServerPlayer sp = srv.getPlayerList().getPlayer(uuid);
                if (sp == null) return;
                sp.sendSystemMessage(Component.literal("[Crash Forensics]"));
                for (String l : lines) sp.sendSystemMessage(Component.literal(" " + l));
            });
        });
    }

    private void tellKnownFix(java.util.UUID uuid, String name) {
        MinecraftServer srv = server;
        IncidentService svc = incidentService;
        if (srv == null || svc == null || writer == null) return;
        long from = System.currentTimeMillis() - cfg.playerFixMessageDays * 86_400_000L;
        String u = uuid.toString();
        writer.execute(() -> {
            IncidentView newest = newestIncidentOf(u, name, from);
            if (newest == null) return;
            String msg = svc.playerFixMessage(newest.id());
            if (msg == null) return;
            String incidentId = newest.id();
            srv.execute(() -> {
                ServerPlayer sp = srv.getPlayerList().getPlayer(uuid);
                if (sp != null) {
                    sp.sendSystemMessage(Component.literal(msg));
                    CrashForensics.LOGGER.info("[CrashForensics] told {} the known fix for incident {}", name, incidentId);
                }
            });
        });
    }

    @SubscribeEvent
    public void onLogout(PlayerEvent.PlayerLoggedOutEvent e) {
        if (feed == null || !(e.getEntity() instanceof ServerPlayer p)) return;
        PlayerTrail t = live.remove(p.getUUID());
        if (t == null) return;
        t.markClosed(System.currentTimeMillis());
        liveByName.remove(key(t.name()), t);
        closedByName.put(key(t.name()), t);
    }

    /** VERIFY against the MDK: ChunkWatchEvent.Sent accessor names (getPlayer / getPos / getLevel). */
    @SubscribeEvent
    public void onChunkSent(ChunkWatchEvent.Sent e) {
        if (feed == null) return;
        PlayerTrail t = live.get(e.getPlayer().getUUID());
        if (t == null) return;
        t.addChunk(System.currentTimeMillis(), server.getTickCount(),
                e.getLevel().dimension().location().toString(), e.getPos().x, e.getPos().z);
    }

    @SubscribeEvent
    public void onServerTick(ServerTickEvent.Post e) {
        if (feed == null) return;
        long tick = server.getTickCount();
        if (tick % cfg.positionSampleTicks == 0) {
            for (ServerPlayer p : server.getPlayerList().getPlayers()) {
                PlayerTrail t = live.get(p.getUUID());
                if (t != null) sample(p, t);
            }
        }
        processPending(DRAIN_PER_TICK);
        if (tick % 20 == 0) publishLive();
        if (tick % 600 == 0 && writer != null) {   // every 30 s: who is online, for the server crash incident if this run goes down
            List<String> names = new ArrayList<>();
            for (ServerPlayer p : server.getPlayerList().getPlayers()) names.add(p.getGameProfile().getName());
            double mspt = server.getAverageTickTimeNanos() / 1_000_000.0;
            long start = runStartMs, now = System.currentTimeMillis();
            Path r = root;
            writer.execute(() -> ServerCrashes.writeMarker(r, start, now, names, mspt));
        }
        if (tick % 1200 == 0 && tick > 0) sampleStats();
        runQueuedActions();
        if (tick % cfg.controlSampleTicks == 0 && tick > 0) {
            sampleControl();
            long nowMs = System.currentTimeMillis();
            if (nowMs - lastRetentionMs > 3_600_000L) { lastRetentionMs = nowMs; writer.execute(writer::prune); }
        }
        if (!hookChecked && tick > 200) {
            hookChecked = true;
            long seen = feed.eventsSeen.get();
            if (seen > 0) CrashForensics.LOGGER.info("[CrashForensics] log hook OK ({} events seen so far)", seen);
            else CrashForensics.LOGGER.error("[CrashForensics] log hook is NOT receiving events; incidents will not be recorded");
        }
    }

    /** Server thread: one sample per minute for the charts and the health grade. VERIFY: getAverageTickTimeNanos exists in 1.21.1 (already used for the live tick time). */
    private void sampleStats() {
        var s = stats;
        if (s == null) return;
        double mspt = server.getAverageTickTimeNanos() / 1_000_000.0;
        Runtime rt = Runtime.getRuntime();
        long now = System.currentTimeMillis();
        s.add(new com.fjornlabs.crashforensics.core.ServerStats.Sample(now, com.fjornlabs.crashforensics.core.ServerStats.tpsFromMspt(mspt), mspt,
                server.getPlayerCount(), (int) ((rt.totalMemory() - rt.freeMemory()) >> 20), (int) (rt.maxMemory() >> 20)), now);
        if (++statsSinceSave >= 10) { statsSinceSave = 0; writer.execute(s::save); }
    }

    /** "id version" for every loaded mod. VERIFY: ModList#getMods and IModInfo#getModId/getVersion in NeoForge 21.1. */
    private static List<String> serverModList() {
        List<String> out = new ArrayList<>();
        try {
            for (net.neoforged.neoforgespi.language.IModInfo m : net.neoforged.fml.ModList.get().getMods()) out.add(m.getModId() + " " + m.getVersion());
        } catch (RuntimeException | LinkageError e) {
            CrashForensics.LOGGER.warn("[CrashForensics] could not read the mod list: {}", e.toString());
        }
        return out;
    }

    /** Server thread. Anonymous baseline: where a random online player is and what block entities are around. */
    private void sampleControl() {
        List<PlayerTrail> candidates = new ArrayList<>();
        long now = System.currentTimeMillis();
        for (PlayerTrail t : live.values()) {
            if (now - t.joinedMs() >= MIN_SESSION_FOR_CONTROL_MS) candidates.add(t);
        }
        if (candidates.isEmpty()) return;
        PlayerTrail.Snapshot snap = candidates.get(ThreadLocalRandom.current().nextInt(candidates.size())).snapshot();
        if (snap.positions().isEmpty()) return;
        PlayerTrail.PosSample last = snap.positions().get(snap.positions().size() - 1);
        JsonObject census = BlockEntityCensus.run(server, snap, cfg);
        JsonObject rec = ControlStore.build(now, last.dim(), ((int) Math.floor(last.x())) >> 4, ((int) Math.floor(last.z())) >> 4, census);
        writer.execute(() -> {
            try {
                ControlStore.append(root.resolve("controls.jsonl"), rec, cfg.maxControlLines);
            } catch (java.io.IOException e) {
                CrashForensics.LOGGER.warn("[CrashForensics] could not write control sample: {}", e.getMessage());
            }
        });
    }

    /** Writer thread. Never touches game state. */
    private void refreshSuspects() {
        long now = System.currentTimeMillis();
        SuspectsRunner.Result r = SuspectsRunner.runFull(root, cfg, now, s -> CrashForensics.LOGGER.warn("[CrashForensics] {}", s));
        try {
            com.google.gson.JsonArray modAlerts = com.fjornlabs.crashforensics.incident.ModSuspects.compute(root.resolve("incidents"), r.views(), modInventory,
                    cfg.modAlertMinCount, cfg.suspectWindowDays, now);
            for (var el : modAlerts) {
                var m = el.getAsJsonObject();
                var fix = incidentService.bestFix("mod:" + m.get("mod").getAsString());
                if (fix != null) m.add("knownFix", fix);
            }
            r.report().add("modSuspects", modAlerts);
            mergeCrashReportSpots(r.report(), com.fjornlabs.crashforensics.incident.ClientSpots.compute(incidentStore, r.views(), cfg.suspectWindowDays, now));
        } catch (RuntimeException ex) {
            CrashForensics.LOGGER.warn("[CrashForensics] mod alerts skipped: {}", ex.toString());
        }
        suspectsText = r.text();
        republishSuspects(r.report());
        incidentViews = List.copyOf(r.views());
    }

    /**
     * Crash reports that name a block entity or entity at exact coordinates: they strengthen the chunk alert there, or become
     * one of their own (fromCrashReports) when no player trail points at that chunk.
     */
    private static void mergeCrashReportSpots(com.google.gson.JsonObject report, com.google.gson.JsonArray spots) {
        if (spots.isEmpty()) return;
        com.google.gson.JsonArray peaks = report.get("chunkPeaks") instanceof com.google.gson.JsonArray a ? a : new com.google.gson.JsonArray();
        for (var el : spots) {
            var s = el.getAsJsonObject();
            com.google.gson.JsonObject hit = null;
            for (var pe : peaks) {
                if (pe instanceof com.google.gson.JsonObject p && p.has("dim") && p.get("dim").getAsString().equals(s.get("dim").getAsString())
                        && p.get("cx").getAsInt() == s.get("cx").getAsInt() && p.get("cz").getAsInt() == s.get("cz").getAsInt()) { hit = p; break; }
            }
            if (hit == null) {
                hit = new com.google.gson.JsonObject();
                for (String k : new String[] {"dim", "cx", "cz", "blockX", "blockZ", "players", "playerNames"}) hit.add(k, s.get(k).deepCopy());
                hit.addProperty("incidents", s.get("reports").getAsInt());
                hit.addProperty("score", 0.0);
                hit.addProperty("fromCrashReports", true);
                peaks.add(hit);
            }
            hit.addProperty("crashReports", s.get("reports").getAsInt());
            hit.add("crashReportTypes", s.get("types").deepCopy());
            hit.addProperty("crashBlockX", s.get("blockX").getAsInt());
            hit.addProperty("crashBlockY", s.get("blockY").getAsInt());
            hit.addProperty("crashBlockZ", s.get("blockZ").getAsInt());
        }
        report.add("chunkPeaks", peaks);
    }

    private com.google.gson.JsonObject lastReport = new com.google.gson.JsonObject();

    /** Writer thread (and dismiss/restore calls, which are serialized through the writer). Dismissed suspects are hidden everywhere. */
    private synchronized void republishSuspects(com.google.gson.JsonObject report) {
        if (report != null) lastReport = report;
        var b = suspectBoard;
        if (b == null) return;
        b.setRaw(lastReport);
        com.google.gson.JsonObject f = b.filtered();
        suspectsJson = new com.google.gson.GsonBuilder().disableHtmlEscaping().create().toJson(f);
        if (report != null) alertSuspects(f);
    }

    /** Writer thread. Alerts once per chunk, again only if more different players are involved. */
    private void alertSuspects(com.google.gson.JsonObject report) {
        try {
            DiscordService d = discord;
            var peaks = report.get("chunkPeaks");
            if (!(peaks instanceof com.google.gson.JsonArray arr)) return;
            for (var el : arr) {
                if (!(el instanceof com.google.gson.JsonObject p)) continue;
                int players = p.get("players").getAsInt();
                boolean popular = p.has("popularArea") && p.get("popularArea").getAsBoolean();
                String k = p.get("dim").getAsString() + ":" + p.get("cx").getAsInt() + ":" + p.get("cz").getAsInt();
                Integer before = alertedSuspects.get(k);
                if (players < cfg.suspectMinPlayers || popular || (before != null && before >= players)) continue;
                alertedSuspects.put(k, players);
                if (!suspectBaselineDone || d == null) continue; // first pass after start is silent
                d.chunkAlert(p);
            }
            // mod alerts: once per mod and kind, again only when the count grows
            if (report.get("modSuspects") instanceof com.google.gson.JsonArray mods) {
                for (var el : mods) {
                    if (!(el instanceof com.google.gson.JsonObject m)) continue;
                    String k = "mod:" + m.get("key").getAsString();
                    int count = m.get("count").getAsInt();
                    Integer before = alertedSuspects.get(k);
                    if (before != null && before >= count) continue;
                    alertedSuspects.put(k, count);
                    if (!suspectBaselineDone || d == null) continue;
                    d.modAlert(m);
                }
            }
        } catch (RuntimeException ex) {
            CrashForensics.LOGGER.warn("[CrashForensics] suspect alert skipped: {}", ex.toString());
        } finally {
            suspectBaselineDone = true;
        }
    }

    private void startPanel() {
        if (!cfg.panelEnabled) return;
        staffCheck = new StaffCheck(cfg.panelStaffPermission, cfg.panelStaffFallbackLevel, cfg.panelAdminPermission, cfg.panelAdminFallbackLevel, m -> CrashForensics.LOGGER.info("[CrashForensics] {}", m));
        staffCheck.init();
        links = new LinkStore(System::currentTimeMillis, root.resolve("staff-links.json"), m -> CrashForensics.LOGGER.warn("[CrashForensics] {}", m));
        java.nio.file.Path keystore = cfg.panelTlsKeystore.isBlank() ? null : root.resolve(cfg.panelTlsKeystore).normalize();
        try {
            panel = PanelServer.start(new PanelServer.Config(cfg.panelBind, cfg.panelPort, cfg.panelAllowedHosts, cfg.panelPublicUrl,
                            cfg.panelSharedTokenActions, keystore, cfg.panelTlsKeystorePassword,
                            cfg.clientUploadEnabled, cfg.clientUploadMaxPerHour, cfg.clientUploadMaxKb),
                    new PanelBridge(), links, incidentService, root.resolve("tokens.json"), m -> CrashForensics.LOGGER.info("[CrashForensics] panel: {}", m));
            CrashForensics.LOGGER.info("[CrashForensics] panel on {}://{}:{}/ (tokens in {}). Forward TCP port {} on your router to reach it from outside.",
                    panel.tls() ? "https" : "http", cfg.panelBind, panel.port(), root.resolve("tokens.json"), panel.port());
        } catch (java.io.IOException | RuntimeException ex) {
            panel = null;
            CrashForensics.LOGGER.warn("[CrashForensics] panel not started: {}", ex.getMessage());
        }
    }

    private boolean isStaffNow(ServerPlayer p) { StaffCheck sc = staffCheck; return sc != null && sc.isStaff(p); }

    /** Server thread, once a second: an immutable copy for the HTTP threads. */
    private void publishLive() {
        List<PanelHost.Who> who = new ArrayList<>();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (who.size() >= 200) break;
            who.add(new PanelHost.Who(p.getUUID(), p.getGameProfile().getName(), isStaffNow(p)));
        }
        liveState = new PanelHost.Live(System.currentTimeMillis(), server.getAverageTickTimeNanos() / 1_000_000.0, List.copyOf(who));
    }

    /**
     * Server thread: runs what staff asked for in the panel, AS that player, so the player's own permissions
     * apply exactly as if they had typed it. Re-checks staff status at the moment of running.
     */
    private void runQueuedActions() {
        for (int i = 0; i < 3; i++) {
            QueuedAction pc = panelCommands.poll();
            if (pc == null) return;
            try {
                ServerPlayer p = server.getPlayerList().getPlayer(pc.player());
                if (p == null) continue; // went offline meanwhile
                StaffCheck sc = staffCheck;
                if (sc == null || !sc.isStaff(p)) {
                    CrashForensics.LOGGER.warn("[CrashForensics] panel action for {} dropped: no longer staff", p.getGameProfile().getName());
                    continue;
                }
                // VERIFY in 1.21.1: Entity#createCommandSourceStack() and Commands#performPrefixedCommand(CommandSourceStack, String)
                server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), pc.command());
                CrashForensics.LOGGER.info("[CrashForensics] panel ran for {}: /{}", p.getGameProfile().getName(), pc.command());
            } catch (RuntimeException ex) {
                CrashForensics.LOGGER.warn("[CrashForensics] panel command failed: {}", ex.toString());
            }
        }
    }

    /** What the HTTP threads see. Only snapshots and queues; no game state. */
    private final class PanelBridge implements PanelHost {
        @Override public Live live() { return liveState; }
        @Override public String statusLine() { DisconnectFeed f = feed; return f == null ? "not active" : f.statsLine(); }
        @Override public void incidentChanged(String id) { DiscordService d = discord; if (d != null) d.touch(id); }
        @Override public void incidentDeleted(String id) { DiscordService d = discord; if (d != null) d.deleted(id); }

        @Override public String suspectsJson() { return suspectsJson; }
        @Override public List<IncidentView> incidents() { return incidentViews; }
        @Override public List<com.fjornlabs.crashforensics.core.ServerStats.Sample> statsSamples() { var s = stats; return s == null ? List.of() : s.snapshot(); }
        @Override public com.google.gson.JsonObject modsJson() { var m = modInventory; return m == null ? new com.google.gson.JsonObject() : m.snapshot(); }
        @Override public void clientUploadAccepted(String incidentId) {
            writer.execute(ForensicsEvents.this::refreshSuspects);
            DiscordService d = discord;
            if (d != null) d.touch(incidentId);   // new client-only crash, or more evidence for an existing incident
        }
        @Override public void analysisChanged() { writer.execute(ForensicsEvents.this::refreshSuspects); }
        @Override public void dismissSuspect(String kind, String dim, int cx, int cz, String by) {
            var b = suspectBoard; if (b == null) return;
            b.dismiss(kind, dim, cx, cz, by);
            republishSuspects(null); // cheap JSON work, done now so the panel sees it at once
        }
        @Override public void restoreSuspect(String kind, String dim, int cx, int cz) {
            var b = suspectBoard; if (b == null) return;
            b.restore(kind, dim, cx, cz);
            republishSuspects(null); // cheap JSON work, done now so the panel sees it at once
        }
        @Override public com.google.gson.JsonArray dismissedSuspects() {
            var b = suspectBoard; return b == null ? new com.google.gson.JsonArray() : b.dismissedJson();
        }
        @Override public boolean actionsEnabled() { return cfg.panelActionsEnabled; }
        @Override public String requestTeleport(java.util.UUID player, String dim, int x, int z) {
            for (PanelHost.Who w : liveState.players()) if (w.id().equals(player)) return queueTeleport(w, dim, x, z, "Teleporting you.");
            return "You are not online in the game right now, so there is nobody to teleport.";
        }
        private String queueTeleport(PanelHost.Who w, String dim, int x, int z, String ok) {
            if (panelCommands.size() >= PANEL_COMMAND_QUEUE_CAP) return "Too many queued actions, try again in a moment.";
            // dim matches [a-z0-9_.-]+:[a-z0-9_./-]+ and x/z are integers (validated by the panel).
            // Safe mode: /spreadplayers puts the player on solid ground at the top of the column (no spectator mode, no
            // suffocating in rock). VERIFY it works across dimensions; if not, set panelTeleportSafe=false (plain tp, same height).
            String cmd = cfg.panelTeleportSafe
                    ? "execute in " + dim + " run spreadplayers " + x + " " + z + " 0 2 false @s"
                    : "execute in " + dim + " run tp @s " + x + " ~ " + z;
            panelCommands.add(new QueuedAction(w.id(), cmd));
            return ok;
        }
    }

    @SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent e) {
        ForensicsCommands.register(e.getDispatcher(), new Services());
    }

    /** What the command classes may see of this mod. */
    private final class Services implements ForensicsServices {
        @Override public void lastCrash(ServerPlayer player) { ForensicsEvents.this.lastCrash(player); }
        @Override public com.fjornlabs.crashforensics.core.ForensicsConfig config() { return cfg; }
        @Override public boolean active() { return feed != null; }
        @Override public String statusLine() { DisconnectFeed f = feed; return f == null ? "not active" : f.statsLine(); }
        @Override public String suspectsText() { return suspectsText; }
        @Override public IncidentService incidents() { return incidentService; }
        @Override public DiscordService discord() { return discord; }
        @Override public List<String> reloadAll() { return ForensicsEvents.this.reloadAll(); }
        @Override public String reloadDiscord() {
            DiscordService d = discord;
            if (d == null) return "Discord is not available (the mod is not active).";
            d.apply(DiscordSettings.loadOrCreate(root, null, m -> CrashForensics.LOGGER.warn("[CrashForensics] {}", m)));
            return d.statusLine();
        }
        @Override public LinkStore links() { return links; }
        @Override public boolean panelTls() { PanelServer ps = panel; return ps != null && ps.tls(); }
        @Override public int panelPort() { PanelServer ps = panel; return ps == null ? -1 : ps.port(); }
        @Override public boolean isStaff(ServerPlayer p) { StaffCheck sc = staffCheck; return sc != null && sc.isStaff(p); }
        @Override public boolean isAdmin(ServerPlayer p) { StaffCheck sc = staffCheck; return sc != null && sc.isAdmin(p); }
    }

    private void sample(ServerPlayer p, PlayerTrail t) {
        t.addPosition(System.currentTimeMillis(), server.getTickCount(),
                p.level().dimension().location().toString(), p.getX(), p.getY(), p.getZ());
    }

    private void processPending(int max) {
        List<DisconnectFeed.Pending> batch = new ArrayList<>();
        feed.drain(max, batch);
        for (DisconnectFeed.Pending p : batch) {
            try {
                process(p);
            } catch (RuntimeException ex) {
                CrashForensics.LOGGER.error("[CrashForensics] failed to build incident", ex);
            }
        }
    }

    /**
     * /forensics reload (server thread): config.json, discord.json, rules.json and mod-rules.json. A broken config.json
     * changes nothing. Most settings apply at once (they are read live); the panel restarts itself if one of its settings
     * changed; the few that only work at start are named. Alerts are recalculated afterwards.
     */
    private List<String> reloadAll() {
        List<String> out = new ArrayList<>();
        if (feed == null) { out.add("CrashForensics is not active."); return out; }
        java.util.function.Consumer<String> warn = s -> CrashForensics.LOGGER.warn("[CrashForensics] {}", s);
        List<String> problems = new ArrayList<>();
        com.fjornlabs.crashforensics.core.ForensicsConfig fresh = com.fjornlabs.crashforensics.core.ForensicsConfig.tryLoad(root.resolve("config.json"), problems::add);
        if (fresh == null) out.add("config.json: " + String.join("; ", problems));
        else {
            List<String> changed = cfg.differences(fresh);
            boolean panelChanged = changed.stream().anyMatch(n -> n.startsWith("panel") || n.startsWith("clientUpload"));
            List<String> needRestart = changed.stream().filter(n -> n.equals("enabled") || n.equals("statsHistoryHours")).map(com.fjornlabs.crashforensics.core.ForensicsConfig::fileName).toList();
            cfg.copyFrom(fresh);
            feed.reloadFilter(warn);
            if (changed.isEmpty()) out.add("config.json: no changes.");
            else out.add("config.json: " + changed.size() + " setting(s) changed: " + String.join(", ", changed.stream().limit(10).map(com.fjornlabs.crashforensics.core.ForensicsConfig::fileName).toList())
                    + (changed.size() > 10 ? ", ..." : ""));
            if (panelChanged) {
                if (panel != null) { panel.stop(); panel = null; }
                if (links != null) links.shutdown();
                startPanel();
                out.add(panel != null ? "Panel restarted with the new settings (personal links still work)." : "Panel is off now" + (cfg.panelEnabled ? " (it could not start: see the server log)." : "."));
            }
            if (!needRestart.isEmpty()) out.add("Needs a server restart to take effect: " + String.join(", ", needRestart));
        }
        DiscordService d = discord;
        if (d != null) { d.apply(DiscordSettings.loadOrCreate(root, null, warn)); out.add("discord.json: " + d.statusLine()); }
        var rs = com.fjornlabs.crashforensics.analyzer.RuleSet.load(root.resolve("rules.json"));
        out.add("rules.json: " + rs.rules().size() + " rules active" + (rs.problems().isEmpty() ? "." : "; problems: " + String.join("; ", rs.problems().stream().limit(3).toList())));
        var mi = modInventory;
        if (mi != null) {
            var mr = mi.readRules();
            out.add("mod-rules.json: " + mr.list().size() + " rule(s)" + (mr.problems().isEmpty() ? "." : "; problems: " + String.join("; ", mr.problems().stream().limit(3).toList())));
        }
        writer.execute(this::refreshSuspects);
        out.add("Alerts are being recalculated with the new settings.");
        CrashForensics.LOGGER.info("[CrashForensics] configs reloaded: {}", String.join(" | ", out));
        return out;
    }

    /** What the Discord service may ask of the mod. Thread-safe: only published snapshots. */
    private final class DiscordHost implements DiscordService.Host {
        @Override public List<IncidentView> views() { return incidentViews; }
        @Override public com.google.gson.JsonElement suspects() {
            String sj = suspectsJson;
            try { return sj == null || sj.isBlank() ? null : com.google.gson.JsonParser.parseString(sj); } catch (RuntimeException e) { return null; }
        }
        @Override public String incidentLink(String id) { return ForensicsEvents.this.incidentLink(id); }
        @Override public String panelLink() { return cfg.panelEnabled && !cfg.panelPublicUrl.isBlank() ? cfg.panelPublicUrl.replaceAll("/+$", "") + "/" : null; }
        @Override public String healthLine() {
            var st = stats;
            if (st == null) return null;
            long now = System.currentTimeMillis();
            int inc24 = 0;
            for (IncidentView v : incidentViews) if (now - v.timeMs() <= 86_400_000L) inc24++;
            var h = com.fjornlabs.crashforensics.core.HealthGrade.compute(st.snapshot(), now, inc24, 0, 0);
            return "Grade " + h.grade() + " (" + h.score() + "/100): " + h.label();
        }
    }

    /** Link to the incident page for the Discord post; null unless panelPublicUrl is set (the link carries no token). */
    private String incidentLink(String id) {
        if (!cfg.panelEnabled || cfg.panelPublicUrl.isBlank()) return null;
        return cfg.panelPublicUrl.replaceAll("/+$", "") + "/#incident=" + id;
    }

    private void process(DisconnectFeed.Pending p) {
        PlayerTrail trail = findTrail(p);
        PlayerTrail.Snapshot snap = trail == null ? null : trail.snapshot();
        JsonObject census = snap == null ? null : BlockEntityCensus.run(server, snap, cfg);
        double mspt = server.getAverageTickTimeNanos() / 1_000_000.0; // VERIFY: exists in 1.21.1 MinecraftServer
        String stem = writer.newStem(p.wallMs(), p.disconnect().name());
        JsonObject incident = IncidentBuilder.build(stem, p, snap, census, mspt, server.getPlayerCount());
        writer.submit(stem, incident);
        final int tailLines = cfg.incidentLogTailLines;
        writer.execute(() -> incidentService.mergeClientIncidents(stem));
        writer.execute(() -> incidentService.attachServerLogTail(stem, tailLines));
        writer.execute(this::refreshSuspects);
        writer.execute(() -> incidentService.rebuildReport(stem)); // again, now that the ranking includes this incident
        DiscordService dn = discord;
        if (dn != null) dn.touch(stem);   // posted after the delay, once logs and analysis are in
        CrashForensics.LOGGER.info("[CrashForensics] incident recorded: {} ({}) -> incidents/{}/",
                p.disconnect().name(), p.category().key(), stem);
    }

    private PlayerTrail findTrail(DisconnectFeed.Pending p) {
        DisconnectParser.Disconnect d = p.disconnect();
        if (d.phase() != DisconnectParser.Phase.PLAY || d.name() == null) return null;
        String k = key(d.name());
        PlayerTrail closed = closedByName.get(k);
        if (closed != null && closed.closedMs() >= p.wallMs() - CLOSED_MATCH_SLACK_MS) return closed;
        PlayerTrail l = liveByName.get(k);
        if (l != null && l.joinedMs() <= p.wallMs()) return l;
        return null;
    }

    private static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }
}
