package com.fjornlabs.crashforensics.mc;

import com.fjornlabs.crashforensics.CrashForensics;
import com.fjornlabs.crashforensics.analyzer.Analyzer;
import com.fjornlabs.crashforensics.analyzer.RuleSet;
import com.fjornlabs.crashforensics.analyzer.RulesFile;
import com.fjornlabs.crashforensics.command.ForensicsCommands;
import com.fjornlabs.crashforensics.core.*;
import com.fjornlabs.crashforensics.incident.*;
import com.fjornlabs.crashforensics.log.DisconnectAppender;
import com.fjornlabs.crashforensics.net.MyReports;
import com.fjornlabs.crashforensics.panel.LinkStore;
import com.fjornlabs.crashforensics.panel.PanelHost;
import com.fjornlabs.crashforensics.panel.PanelServer;
import com.google.gson.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.storage.LevelResource;
import net.neoforged.bus.api.SubscribeEvent;
import net.neoforged.fml.ModList;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.level.ChunkWatchEvent;
import net.neoforged.neoforge.event.server.ServerStartedEvent;
import net.neoforged.neoforge.event.server.ServerStartingEvent;
import net.neoforged.neoforge.event.server.ServerStoppingEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;
import net.neoforged.neoforge.network.PacketDistributor;
import net.neoforged.neoforgespi.language.IModInfo;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * All game-facing logic of the server side. Event handlers run on the server thread: they only collect (disconnects
 * from the Log4j appender, player trails, tick times, lag captures) and hand the work to the background writer thread,
 * which writes incidents, runs the analysis, recalculates alerts and talks to Discord. The panel only ever sees the
 * immutable snapshots published here.
 */
public final class ForensicsEvents {
    private static final int DRAIN_PER_TICK = 5;
    private static final long CLOSED_MATCH_SLACK_MS = 3_000;

    MinecraftServer server;
    ForensicsConfig cfg;
    DisconnectFeed feed;
    IncidentWriter writer;
    private IncidentStore incidentStore;
    IncidentService incidentService;
    private long lastRetentionMs;
    private long lastStatsMs = System.currentTimeMillis(), lastHealthMs = System.currentTimeMillis();
    ServerStats stats;
    ModInventory modInventory;
    private int statsSinceSave;
    private DisconnectAppender appender;
    private boolean hookChecked;
    Path root;
    // Writer-thread-only state for the report and alerts.
    private boolean suspectBaselineDone;
    private final Map<String, Integer> alertedSuspects = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Integer> eldest) {
            return size() > 200;
        }
    };
    volatile DiscordService discord;
    // Panel: everything below is either an immutable snapshot (volatile) or a queue the server thread drains.
    PanelServer panel;
    volatile PanelHost.Live liveState = new PanelHost.Live(0L, 0.0, List.of());
    volatile String suspectsJson = "";
    volatile SuspectBoard suspectBoard;
    volatile List<IncidentView> incidentViews = List.of();
    long runStartMs;
    private volatile long lastSpikePostMs, lastSpikeLogMs;
    private final LagWatch lagWatch = new LagWatch();
    private final HealthWatch healthWatch = new HealthWatch();
    final RuntimeWatch runtimeWatch = new RuntimeWatch();
    final SparkBridge spark = new SparkBridge();
    volatile LogWatch logWatch;
    volatile ModUpdates modUpdates;
    volatile CurseForge curseForge;
    volatile Maintenance maintenance;
    volatile com.fjornlabs.crashforensics.core.GivenRoles givenRoles;

    /**
     * Starts (minutes > 0), ends (0) or only reports (-1) maintenance mode. Returns a message for whoever asked.
     */
    String setMaintenance(int minutes, String by) {
        Maintenance m = maintenance;
        if (m == null) return "CrashForensics is not active.";
        long now = System.currentTimeMillis();
        java.time.format.DateTimeFormatter hm = java.time.format.DateTimeFormatter.ofPattern("HH:mm");
        if (minutes < 0)
            return m.active(now) ? "Maintenance mode is on until " + hm.format(java.time.LocalTime.ofInstant(java.time.Instant.ofEpochMilli(m.untilMs()), java.time.ZoneId.systemDefault())) + " (started by " + m.by() + ")." : "Maintenance mode is off.";
        boolean was = m.active(now);
        m.set(minutes, by, now);
        if (minutes == 0) {
            if (was) CrashForensics.LOGGER.info("[CrashForensics] maintenance mode ended by {}", by);
            return was ? "Maintenance mode ended: incidents are recorded again." : "Maintenance mode was not on.";
        }
        String until = hm.format(java.time.LocalTime.ofInstant(java.time.Instant.ofEpochMilli(m.untilMs()), java.time.ZoneId.systemDefault()));
        CrashForensics.LOGGER.info("[CrashForensics] maintenance mode {} by {} until {}", was ? "extended" : "started", by, until);
        return "Maintenance mode is on until " + until + ": disconnects, lag and restarts are not recorded as incidents meanwhile. Crash reports still are.";
    }

    /**
     * Staff ask the incident's player for their log (panel button or Discord button). Returns a message.
     */
    String askForLog(String id, String by) {
        JsonObject d = incidentService.detail(id);
        JsonObject inc = d.getAsJsonObject("incident");
        String cat = inc.has("category") ? inc.get("category").getAsString() : "";
        String name = inc.get("player") instanceof JsonObject p && p.has("name") ? p.get("name").getAsString() : "";
        if (cat.equals("server") || cat.equals("lag") || cat.equals("health") || !name.matches("[A-Za-z0-9_]{1,16}"))
            throw new Refused("This incident has no player to ask.");
        // an open ask for the same incident is shown again instead of adding a second one
        String request = asks.values().stream().filter(a -> a.incidentId().equals(id) && a.player().equalsIgnoreCase(name))
                .map(Ask::request).findFirst().orElse(null);
        if (request == null) {
            byte[] raw = new byte[18];
            new java.security.SecureRandom().nextBytes(raw);
            request = java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
            asks.put(request, new Ask(request, id, name, System.currentTimeMillis(), new boolean[1]));
        }
        MinecraftServer srv = server;
        String result;
        if (srv == null) result = "offline";
        else {
            java.util.concurrent.CompletableFuture<String> f = new java.util.concurrent.CompletableFuture<>();
            srv.execute(() -> {
                ServerPlayer sp = srv.getPlayerList().getPlayerByName(name);
                if (sp == null) f.complete("offline");
                else f.complete(deliverAsks(sp) > 0 ? "sent" : "no-mod");
            });
            try {
                result = f.get(3, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception e) {
                result = "offline";
            }
        }
        String note = switch (result) {
            case "sent" -> by + " asked " + name + " for their log; the request is shown in their game.";
            case "no-mod" -> by + " asked " + name + " for their log, but their game has no CrashForensics client part right now; the request waits for a join with it (7 days).";
            default -> by + " asked " + name + " for their log; they get the request when they next join (valid 7 days).";
        };
        try {
            incidentService.addNote(id, "CrashForensics", note);
        } catch (RuntimeException ignored) {
        }
        return switch (result) {
            case "sent" -> "Asked: " + name + " sees a \"Send my log\" link in game now.";
            case "no-mod" -> name + "'s game has no CrashForensics client part right now. The request waits: it shows up if they join with it (7 days). Otherwise ask for latest.log in a ticket.";
            default -> name + " is offline: they get the request when they next join (valid 7 days).";
        };
    }

    /** Maintenance mode is on: planned downtime, nothing is recorded as an incident (crash reports aside). */
    boolean inMaintenance() {
        Maintenance m = maintenance;
        return m != null && m.active(System.currentTimeMillis());
    }
    volatile ClientPack clientPack;
    final java.util.concurrent.atomic.AtomicLong packCompareSince = new java.util.concurrent.atomic.AtomicLong();
    private volatile long lastPackTryMs;
    private long lastLogWatchMs;
    private volatile long lastLogPostMs;
    volatile JsonObject sparkLive;                     // spark's numbers from the last health check, or null
    final Deque<JsonObject> sparkRuns = new ConcurrentLinkedDeque<>();   // newest first, at most 10
    private double tickMeanSum, tickP95Max, tickMaxMax;
    private int tickWindows;   // server thread: tick times since the last health check
    private final EntityWatch entityWatch = new EntityWatch();
    private final DisconnectBurst disconnectBurst = new DisconnectBurst();
    final DiskWatch diskWatch = new DiskWatch();
    StartupLog startupLog;
    volatile ConfigHistory configHistory;
    private long lastConfigMs = System.currentTimeMillis();
    private long lastEntityMs = System.currentTimeMillis(), lastDiskMs;
    private Path worldDir;
    private long startingAtMs;
    private int modChangesAtStart;
    ModHistory modHistory;

    record QueuedAction(UUID player, String command) {
    }

    final ConcurrentLinkedQueue<QueuedAction> panelCommands = new ConcurrentLinkedQueue<>();
    LinkStore links;
    StaffCheck staffCheck;
    /**
     * Bug reports per player (uuid or name): times of the recent ones, for the limits (1 per 5 minutes, 10 per day).
     */
    private final Map<String, Deque<Long>> reportTimes = new ConcurrentHashMap<>();
    private volatile ReportNotices reportNotices;
    /**
     * Panel link holders' in-game role right now ("admin", "staff", "none"), refreshed on the server thread every 30 s.
     */
    final Map<UUID, String> panelRoles = new ConcurrentHashMap<>();
    private final Set<UUID> panelRolesSeenOnline = ConcurrentHashMap.newKeySet();
    static final int PANEL_COMMAND_QUEUE_CAP = 20;
    private static final long MIN_SESSION_FOR_CONTROL_MS = 30_000;

    private final Map<UUID, PlayerTrail> live = new ConcurrentHashMap<>();
    private final ActionWatch actionWatch = new ActionWatch(live::get, () -> {
        ForensicsConfig c = cfg;
        return c == null ? 0 : c.actionLogMinutes * 60_000L;
    });

    private long lastActionSaveMs, savedActionVersion = -1;

    /**
     * Server thread, every 10 s when something changed: the online players' recent actions go to server-actions.json, so a
     * server crash incident (created at the next start) still has them.
     */
    private void saveActions(long now) {
        long version = 0;
        List<PlayerTrail> trails = new ArrayList<>(live.values());
        for (PlayerTrail t : trails) version = version * 31 + t.actionVersion() + 1;
        if (version == savedActionVersion) return;
        savedActionVersion = version;
        JsonObject players = new JsonObject();
        for (PlayerTrail t : trails) {
            List<PlayerTrail.Action> acts = t.snapshot().actions();
            if (acts.isEmpty()) continue;
            JsonArray a = new JsonArray();
            for (PlayerTrail.Action x : acts.subList(Math.max(0, acts.size() - 150), acts.size())) {
                JsonObject j = new JsonObject();
                j.addProperty("firstMs", x.firstMs());
                j.addProperty("wallMs", x.wallMs());
                j.addProperty("text", x.text());
                if (x.count() > 1) j.addProperty("count", x.count());
                a.add(j);
            }
            players.add(t.name(), a);
        }
        JsonObject o = new JsonObject();
        o.addProperty("savedMs", now);
        o.addProperty("keepMs", cfg.actionLogMinutes * 60_000L);
        o.add("players", players);
        Path r = root;
        writer.execute(() -> ServerCrashes.writeActions(r, o));
    }

    /** Records what players do (registered next to this class). */
    public ActionWatch actionWatch() {
        return actionWatch;
    }
    final Map<String, PlayerTrail> liveByName = new ConcurrentHashMap<>();

    /** Staff asked a player for their log (the panel's "Ask the player for their log"): by one-time request code. */
    record Ask(String request, String incidentId, String player, long createdMs, boolean[] delivered) {
    }

    final Map<String, Ask> asks = new ConcurrentHashMap<>();

    /**
     * Server thread: shows the player every ask they have not answered yet (they just joined, or were asked while online),
     * so a link they did not click comes back at the next join. Returns how many were sent; 0 when their game has no
     * CrashForensics client part.
     */
    int deliverAsks(ServerPlayer p) {
        long now = System.currentTimeMillis();
        asks.values().removeIf(a -> now - a.createdMs() > 7 * 86_400_000L);
        if (!p.connection.hasChannel(com.fjornlabs.crashforensics.net.AskLog.TYPE)) return 0;   // no client part
        int n = 0;
        for (Ask a : asks.values()) {
            if (!a.player().equalsIgnoreCase(p.getGameProfile().getName())) continue;
            PacketDistributor.sendToPlayer(p, new com.fjornlabs.crashforensics.net.AskLog(IncidentCode.of(a.incidentId()), a.request()));
            a.delivered()[0] = true;
            n++;
        }
        return n;
    }
    /**
     * Trails of players who just logged out, so a disconnect logged just before the logout still finds its trail.
     */
    private final Map<String, PlayerTrail> closedByName = Collections.synchronizedMap(
            new LinkedHashMap<String, PlayerTrail>() {
                @Override
                protected boolean removeEldestEntry(Map.Entry<String, PlayerTrail> e) {
                    return size() > 64;
                }
            });

    @SubscribeEvent
    public void onServerStarting(ServerStartingEvent e) {
        startingAtMs = System.currentTimeMillis();
        server = e.getServer();
        Path dir = FMLPaths.GAMEDIR.get().resolve("crash-forensics");
        root = dir;
        cfg = ForensicsConfig.loadOrCreate(dir.resolve("config.json"), s -> CrashForensics.LOGGER.warn("[CrashForensics] {}", s));
        if (!cfg.enabled) {
            CrashForensics.LOGGER.info("[CrashForensics] disabled in config.json");
            return;
        }
        feed = new DisconnectFeed(cfg, s -> CrashForensics.LOGGER.warn("[CrashForensics] {}", s));
        MyReports.onRequest = this::myReports;
        Consumer<String> warn = s -> CrashForensics.LOGGER.warn("[CrashForensics] {}", s);
        incidentStore = new IncidentStore(dir.resolve("incidents"), warn);
        applyArchive();
        incidentService = new IncidentService(incidentStore, dir.resolve("rules.json"), FMLPaths.GAMEDIR.get(), () -> suspectsJson,
                System::currentTimeMillis, warn, new LogFetcher());
        stats = new ServerStats(dir.resolve("stats.json"), cfg.statsHistoryHours, warn);
        stats.load(System.currentTimeMillis());
        modInventory = new ModInventory(dir.resolve("mod-rules.json"), dir.resolve("client-mods.json"), warn);
        modInventory.load();
        modInventory.ensureRulesFile();
        modInventory.setServerMods(serverModList());
        modHistory = new ModHistory(dir.resolve("mod-history.json"), warn);
        modUpdates = new ModUpdates(dir.resolve("mod-updates.json"), warn);
        curseForge = new CurseForge(dir.resolve("curseforge.json"));
        AuditLog.use(new AuditLog(dir.resolve("audit.jsonl")));
        maintenance = new Maintenance(dir.resolve("maintenance.json"));
        givenRoles = new com.fjornlabs.crashforensics.core.GivenRoles(dir.resolve("given-roles.json"));
        clientPack = new ClientPack(dir.resolve("client-pack.json"));
        int modChanges = modHistory.record(modInventory.serverMods(), System.currentTimeMillis());
        if (modChanges > 0)
            CrashForensics.LOGGER.info("[CrashForensics] {} server mod change(s) since the last start recorded (Mods tab)", modChanges);
        modChangesAtStart = modChanges;
        reportNotices = new ReportNotices(dir.resolve("report-notices.json"));
        modInventory.setServerDependencies(serverDependencies());
        configHistory = new ConfigHistory(FMLPaths.GAMEDIR.get(), dir, warn);
        startupLog = new StartupLog(dir.resolve("startups.json"), warn);
        worldDir = server.getWorldPath(LevelResource.ROOT).toAbsolutePath().normalize();
        incidentService.setModInventory(modInventory);
        incidentService.setIssueTrackers(issueTrackers());
        incidentService.setFixStore(new FixStore(dir.resolve("fixes.json"), warn));
        incidentService.setWatchWords(new WatchWords(dir.resolve("watch-words.json"), warn), h -> {
            CrashForensics.LOGGER.info("[CrashForensics] watch word '{}' found in incident {} ({})", h.word(), h.incident(), h.log());
            DiscordService d = discord;
            if (d != null) d.watchHit(h);
        });
        suspectBoard = new SuspectBoard(dir.resolve("dismissed-suspects.json"), System::currentTimeMillis, warn);
        writer = new IncidentWriter(incidentStore, cfg, incidentService::rebuildReport, warn);
        try {
            appender = DisconnectAppender.install(feed);
            logWatch = new LogWatch(dir.resolve("log-watch.json"), warn);
            appender.logWatch = cfg.logWatch ? logWatch : null;
            CrashForensics.LOGGER.info("[CrashForensics] active; incidents go to {}", dir.resolve("incidents"));
            DiscordSettings ds = DiscordSettings.loadOrCreate(dir, cfg, m -> CrashForensics.LOGGER.warn("[CrashForensics] {}", m));
            discord = new DiscordService(dir, incidentService, ds, new DiscordHost(this), m -> CrashForensics.LOGGER.warn("[CrashForensics] {}", m), m -> CrashForensics.LOGGER.info("[CrashForensics] {}", m));
            CrashForensics.LOGGER.info("[CrashForensics] {} (the bot token is never logged; settings in crash-forensics/discord.json, /forensics reload after editing)", discord.statusLine());
            startPanel();
            // Server crashes: what did the last run leave behind? Read the marker before this run overwrites it.
            ServerCrashes.Previous prevRun = ServerCrashes.readMarker(dir);
            runStartMs = System.currentTimeMillis();
            ServerCrashes.writeMarker(dir, runStartMs, runStartMs, List.of(), -1);
            // the last run stopped during maintenance: a planned restart, not an unclean stop
            boolean plannedStop = prevRun != null && maintenance.covered(prevRun.lastAliveMs());
            if (plannedStop) CrashForensics.LOGGER.info("[CrashForensics] the last run stopped during maintenance mode: not recorded as an unclean stop");
            if (cfg.serverCrashIncidents) {
                long startedAt = runStartMs;
                writer.execute(() -> {
                    List<String> crashes = ServerCrashes.check(FMLPaths.GAMEDIR.get(), dir, incidentStore, incidentService, prevRun,
                            cfg.serverUncleanStopIncidents && !plannedStop, startedAt, m -> CrashForensics.LOGGER.info("[CrashForensics] {}", m));
                    DiscordService d = discord;
                    if (d != null) crashes.forEach(d::touch);
                    if (plannedStop)
                        for (String c : crashes)
                            try {
                                incidentService.addNote(c, "CrashForensics", "This crash happened during maintenance mode.");
                            } catch (RuntimeException ignored) {
                            }
                    if (!plannedStop && ServerCrashes.recordRun(dir, prevRun, crashes, startedAt) && !crashes.isEmpty()) {
                        String newest = crashes.get(crashes.size() - 1), cause = incidentService.probableCause(newest);
                        CrashForensics.LOGGER.warn("[CrashForensics] crash loop: the last 3 starts all crashed within 10 minutes (newest incident {}){}", newest, cause == null ? "" : ": " + cause);
                        try {
                            incidentService.addNote(newest, "CrashForensics", "Crash loop: the last 3 starts all crashed within 10 minutes of starting.");
                        } catch (RuntimeException ignored) {
                        }
                        if (d != null) d.crashLoop(newest, cause);
                    }
                });
            }
            writer.execute(this::refreshSuspects);
            writer.execute(this::checkConfigs);
            writer.execute(this::pruneHistories);
            lookUpModChangelogs();
            try {
                RulesFile.ensure(dir);
            } catch (IOException io) {
                CrashForensics.LOGGER.warn("[CrashForensics] could not create rules.json: {}", io.getMessage());
            }
            writer.execute(writer::prune);
            CrashForensics.LOGGER.info("[CrashForensics] analysis is done in the panel (Tools, or on an incident); staff rules: {}", dir.resolve("rules.json"));
        } catch (RuntimeException | LinkageError ex) {
            CrashForensics.LOGGER.error("[CrashForensics] could not install the log hook; no incidents will be recorded", ex);
            feed = null;
        }
    }

    private final Map<UUID, Long> myReportsAsked = new ConcurrentHashMap<>();

    /**
     * Server thread: a player's game asks for their own bug reports (the window's "My reports"). At most once per 3 s per
     * player; looked up on the writer thread (newest 20 of the last 30 days, matched by UUID, or by name for reports
     * without one), answered over the same connection.
     */
    private void myReports(ServerPlayer p) {
        MinecraftServer srv = server;
        IncidentService svc = incidentService;
        IncidentWriter w = writer;
        if (srv == null || svc == null || w == null) return;
        UUID uuid = p.getUUID();
        String name = p.getGameProfile().getName();
        long now = System.currentTimeMillis();
        Long before = myReportsAsked.put(uuid, now);
        if (before != null && now - before < 3_000) return;
        if (myReportsAsked.size() > 2000) myReportsAsked.clear();
        List<IncidentView> views = incidentViews;
        w.execute(() -> {
            JsonObject o = new JsonObject();
            JsonArray list = new JsonArray();
            List<IncidentView> mine = new ArrayList<>();
            for (IncidentView v : views) {
                if (!"report".equals(v.category()) || now - v.timeMs() > 30L * 86_400_000L) continue;
                boolean same = v.uuid() != null && !v.uuid().isBlank() ? v.uuid().equalsIgnoreCase(uuid.toString()) : name.equalsIgnoreCase(v.name());
                if (same) mine.add(v);
            }
            mine.sort(Comparator.comparingLong(IncidentView::timeMs).reversed());
            for (IncidentView v : mine.subList(0, Math.min(20, mine.size()))) {
                JsonObject r = new JsonObject();
                r.addProperty("code", IncidentCode.of(v.id()));
                r.addProperty("timeMs", v.timeMs());
                String st = svc.status(v.id());
                r.addProperty("status", st == null || st.isEmpty() ? "new" : st);
                r.addProperty("text", svc.reportText(v.id()));
                if ("resolved".equals(st)) {
                    String fx = svc.playerFixText(v.id());
                    if (fx != null) r.addProperty("fix", fx.length() > 300 ? fx.substring(0, 299) + "\u2026" : fx);
                }
                list.add(r);
            }
            o.add("reports", list);
            o.addProperty("total", mine.size());
            String json = o.toString();
            srv.execute(() -> {
                ServerPlayer sp = srv.getPlayerList().getPlayer(uuid);
                if (sp != null)
                    PacketDistributor.sendToPlayer(sp, new MyReports.Answer(json.length() > 32_000 ? "{\"error\":\"Too much to show.\"}" : json));
            });
        });
    }

    /**
     * Server thread: how long this start took (process start to accepting players); recorded on the writer thread.
     */
    @SubscribeEvent
    public void onServerStarted(ServerStartedEvent e) {
        if (feed == null || startupLog == null || writer == null) return;
        long now = System.currentTimeMillis();
        long jvmStart = ManagementFactory.getRuntimeMXBean().getStartTime();
        var s = new StartupLog.Start(now, Math.max(0, startingAtMs - jvmStart), Math.max(0, now - startingAtMs),
                modInventory == null ? 0 : modInventory.serverMods().size(), modChangesAtStart > 0);
        CrashForensics.LOGGER.info("[CrashForensics] start took {} s (loading {} s, worlds {} s)", Math.round((s.loadMs() + s.worldMs()) / 1000.0), Math.round(s.loadMs() / 1000.0), Math.round(s.worldMs() / 1000.0));
        var log = startupLog;
        MinecraftServer srv = server;
        writer.execute(() -> {
            JsonObject ev = log.record(s);
            if (ev != null && cfg.healthWatch) srv.execute(() -> recordHealth(ev));
        });
    }

    @SubscribeEvent
    public void onServerStopping(ServerStoppingEvent e) {
        MyReports.onRequest = null;
        if (feed == null) return;
        processPending(Integer.MAX_VALUE);
        if (appender != null) appender.uninstall();
        if (panel != null) {
            panel.stop();
            panel = null;
        }
        if (links != null) links.shutdown();
        writer.close();
        // Clean stop: nothing to report at the next start. A crash also ends here, so keep the marker then (it says who was online).
        if (!ServerCrashes.crashReportSince(FMLPaths.GAMEDIR.get(), runStartMs)) ServerCrashes.clearMarker(root);
        if (stats != null) stats.save();
        DiscordService dn = discord;
        if (dn != null) {
            CrashForensics.LOGGER.info("[CrashForensics] {}", dn.statusLine());
            dn.close();
            discord = null;
        }
        CrashForensics.LOGGER.info("[CrashForensics] session summary: {}", feed.statsLine());
        feed = null;
    }

    @SubscribeEvent
    public void onLogin(PlayerEvent.PlayerLoggedInEvent e) {
        if (feed == null || !(e.getEntity() instanceof ServerPlayer p)) return;
        PlayerTrail t = new PlayerTrail(p.getGameProfile().getName(), p.getUUID().toString(),
                System.currentTimeMillis(), cfg.trailPositionEntries, cfg.trailChunkEntries);
        live.put(p.getUUID(), t);
        if (links != null) server.execute(this::refreshPanelRoles);
        server.execute(this::checkReportNotices);
        liveByName.put(key(t.name()), t);
        sample(p, t);
        if (cfg.playerFixMessages) tellKnownFix(p.getUUID(), t.name());
        if (!asks.isEmpty()) deliverAsks(p);
        if (cfg.knownIssuesOnJoin) tellKnownIssues(p.getUUID());
    }

    /**
     * The newest incident of this player since fromMs, or null. Matches by UUID or name.
     */
    private IncidentView newestIncidentOf(String uuid, String name, long fromMs) {
        IncidentView newest = null;
        for (IncidentView v : incidentViews) {
            boolean same = (v.uuid() != null && !v.uuid().isEmpty() && v.uuid().equalsIgnoreCase(uuid)) || (v.name() != null && v.name().equalsIgnoreCase(name));
            if (same && v.timeMs() >= fromMs && (newest == null || v.timeMs() > newest.timeMs())) newest = v;
        }
        return newest;
    }

    private final Map<UUID, Long> lastCrashAsked = new ConcurrentHashMap<>();

    /**
     * Server thread: /lastcrash. At most once per 10 s per player; the lookup runs on the writer thread.
     */
    void lastCrash(ServerPlayer p) {
        MinecraftServer srv = server;
        IncidentService svc = incidentService;
        if (srv == null || svc == null || writer == null) return;
        UUID uuid = p.getUUID();
        String name = p.getGameProfile().getName();
        long now = System.currentTimeMillis();
        Long before = lastCrashAsked.get(uuid);
        if (before != null && now - before < 10_000) {
            p.sendSystemMessage(Chat.line(Chat.Tone.WARN, "Please wait a few seconds before asking again."));
            return;
        }
        lastCrashAsked.put(uuid, now);
        if (lastCrashAsked.size() > 1000) lastCrashAsked.clear();
        int days = cfg.suspectWindowDays;
        writer.execute(() -> {
            IncidentView v = newestIncidentOf(uuid.toString(), name, now - days * 86_400_000L);
            List<String> lines = v == null ? List.of("No crash recorded for you in the last " + days + " days.") : svc.lastCrashLines(v.id());
            srv.execute(() -> {
                ServerPlayer sp = srv.getPlayerList().getPlayer(uuid);
                if (sp == null) return;
                for (int i = 0; i < lines.size(); i++) {
                    String l = lines.get(i);
                    Chat.Tone tone = i == 0 ? Chat.Tone.PLAIN : l.startsWith("What fixed") ? Chat.Tone.OK : Chat.Tone.INFO;
                    sp.sendSystemMessage(i == 0 ? Chat.line(tone, l) : Chat.text(tone, " " + l));
                }
            });
        });
    }

    private final Map<UUID, Long> knownIssuesToldMs = new ConcurrentHashMap<>();

    /**
     * Server thread: when there are known issues (fixes marked "tell players" that worked in the last 7 days), one chat
     * line about /knownissues, at most once a day per player. The lookup runs on the writer thread.
     */
    private void tellKnownIssues(UUID uuid) {
        long now = System.currentTimeMillis();
        Long last = knownIssuesToldMs.get(uuid);
        if (last != null && now - last < 86_400_000L) return;
        MinecraftServer srv = server;
        IncidentWriter w = writer;
        if (srv == null || w == null) return;
        w.execute(() -> {
            long n = incidentService.knownIssues(50).stream().filter(k -> now - k.lastMs() <= 7 * 86_400_000L).count();
            if (n == 0) return;
            srv.execute(() -> {
                ServerPlayer sp = srv.getPlayerList().getPlayer(uuid);
                if (sp == null) return;
                knownIssuesToldMs.put(uuid, now);
                net.minecraft.network.chat.Component link = net.minecraft.network.chat.Component.literal("[Show them]").withStyle(st -> st
                        .withColor(net.minecraft.ChatFormatting.GREEN)
                        .withClickEvent(new net.minecraft.network.chat.ClickEvent(net.minecraft.network.chat.ClickEvent.Action.RUN_COMMAND, "/knownissues"))
                        .withHoverEvent(new net.minecraft.network.chat.HoverEvent(net.minecraft.network.chat.HoverEvent.Action.SHOW_TEXT, net.minecraft.network.chat.Component.literal("/knownissues"))));
                sp.sendSystemMessage(Chat.line(Chat.Tone.INFO, "There " + (n == 1 ? "is 1 known issue" : "are " + n + " known issues") + " on this server right now. ").append(link));
            });
        });
    }

    /**
     * Server thread: queue the lookup. Writer thread: find the player's newest recent incident and a fix staff marked "tell
     * players". Server thread again: send it, if the player is still online. Never blocks the server thread on file IO.
     */
    private void tellKnownFix(UUID uuid, String name) {
        MinecraftServer srv = server;
        IncidentService svc = incidentService;
        if (srv == null || svc == null || writer == null) return;
        long from = System.currentTimeMillis() - cfg.playerFixMessageDays * 86_400_000L;
        String u = uuid.toString();
        writer.execute(() -> {
            IncidentView newest = newestIncidentOf(u, name, Math.min(from, System.currentTimeMillis() - 86_400_000L));
            if (newest == null) return;
            String fixMsg = cfg.playerFixMessages && newest.timeMs() >= from ? svc.playerFixMessage(newest.id()) : null;
            if (fixMsg == null) return;
            String incidentId = newest.id();
            srv.execute(() -> {
                ServerPlayer sp = srv.getPlayerList().getPlayer(uuid);
                if (sp == null) return;
                if (fixMsg != null) {
                    sp.sendSystemMessage(Chat.line(Chat.Tone.OK, fixMsg));
                    CrashForensics.LOGGER.info("[CrashForensics] told {} the known fix for incident {}", name, incidentId);
                }
            });
        });
    }

    @SubscribeEvent
    public void onLogout(PlayerEvent.PlayerLoggedOutEvent e) {
        if (feed == null || !(e.getEntity() instanceof ServerPlayer p)) return;
        disconnectBurst.logout(System.currentTimeMillis(), p.getGameProfile().getName(), Math.max(0, server.getPlayerCount() - 1));
        PlayerTrail t = live.remove(p.getUUID());
        if (t == null) return;
        t.markClosed(System.currentTimeMillis());
        liveByName.remove(key(t.name()), t);
        closedByName.put(key(t.name()), t);
    }

    /**
     * Remembers which chunks were sent to a player (for the position trail).
     */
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
        if (tick % 100 == 0) {   // the server keeps the last 100 tick times: read them once per 100 ticks
            double[] ts = RuntimeWatch.tickStats(server.getTickTimesNanos());
            if (ts[0] >= 0) {
                tickMeanSum += ts[0];
                tickP95Max = Math.max(tickP95Max, ts[1]);
                tickMaxMax = Math.max(tickMaxMax, ts[2]);
                tickWindows++;
            }
        }
        if (tick % 20 == 0) {
            publishLive();
            JsonObject lag = lagWatch.check(server, cfg, live::get, System.currentTimeMillis());
            if (lag != null) recordLag(lag);
        }
        if (tick % 12_000 == 0 && writer != null)
            writer.execute(this::refreshSuspects);   // every 10 min: spikes also end
        if (tick % 600 == 0) refreshPanelRoles();
        if (tick % 600 == 300) checkReportNotices();
        if (tick % 600 == 0 && writer != null) {   // every 30 s: who is online, for the server crash incident if this run goes down
            List<String> names = new ArrayList<>();
            for (ServerPlayer p : server.getPlayerList().getPlayers()) names.add(p.getGameProfile().getName());
            double mspt = server.getAverageTickTimeNanos() / 1_000_000.0;
            long start = runStartMs, now = System.currentTimeMillis();
            Path r = root;
            writer.execute(() -> ServerCrashes.writeMarker(r, start, now, names, mspt));
        }
        // by the clock, not by tick count: when the server lags, ticks slow down exactly when these matter
        long clock = System.currentTimeMillis();
        if (clock - lastActionSaveMs >= 10_000L && writer != null && cfg.actionLogMinutes > 0) {
            lastActionSaveMs = clock;
            saveActions(clock);
        }
        if (tick > 0 && clock - lastStatsMs >= 60_000L) {
            lastStatsMs = clock;
            sampleStats();
        }
        if (cfg.modUpdateCheck && tick > 2400 && modUpdates != null && clock - Math.max(modUpdates.checkedMs(), lastUpdateCheckTryMs) >= 12 * 3_600_000L)
            checkModUpdates();   // 2 minutes after start, then twice a day
        if (tick > 3600 && clientPack != null && !cfg.clientPack.isEmpty() && curseForge != null && curseForge.hasKey()
                && clock - Math.max(clientPack.checkedMs(), lastPackTryMs) >= 12 * 3_600_000L)
            compareClientPack();   // 3 minutes after start, then twice a day
        if (tick > 0 && clock - lastLogWatchMs >= 60_000L && logWatch != null && writer != null) {
            lastLogWatchMs = clock;
            drainLogWatch(clock);
        }
        if (tick > 0 && clock - lastHealthMs >= 10_000L) {
            lastHealthMs = clock;
            if (cfg.healthWatch && stats != null) checkHealth();
        }
        if (cfg.healthWatch && tick > 0 && clock - lastEntityMs >= EntityWatch.EVERY_MS) {
            lastEntityMs = clock;
            checkEntities(clock);
        }
        if (cfg.healthWatch && tick > 200 && clock - lastDiskMs >= DiskWatch.EVERY_MS && worldDir != null) {
            lastDiskMs = clock;
            Path w = worldDir;
            MinecraftServer srv = server;
            writer.execute(() -> {   // file system work: never on the server thread
                JsonObject ev = diskWatch.check(DiskWatch.measure(w, System.currentTimeMillis()));
                if (ev != null) srv.execute(() -> recordHealth(ev));
            });
        }
        if (tick > 0 && clock - lastConfigMs >= 30 * 60_000L) {
            lastConfigMs = clock;
            writer.execute(this::checkConfigs);
        }
        if (tick % 20 == 0 && cfg.healthWatch) {
            var burst = disconnectBurst.due(clock);
            if (burst != null) recordHealth(burstEvent(burst));
        }
        runQueuedActions();
        if (tick % cfg.controlSampleTicks == 0 && tick > 0) {
            sampleControl();
            long nowMs = System.currentTimeMillis();
            if (nowMs - lastRetentionMs > 3_600_000L) {
                lastRetentionMs = nowMs;
                writer.execute(writer::prune);
                writer.execute(this::pruneHistories);
            }
        }
        if (!hookChecked && tick > 200) {
            hookChecked = true;
            long seen = feed.eventsSeen.get();
            if (seen > 0) CrashForensics.LOGGER.info("[CrashForensics] log hook OK ({} events seen so far)", seen);
            else
                CrashForensics.LOGGER.error("[CrashForensics] log hook is NOT receiving events; incidents will not be recorded");
        }
    }

    /**
     * Server thread: one sample per minute for the charts and the health grade.
     */
    private void sampleStats() {
        var s = stats;
        if (s == null) return;
        double mspt = server.getAverageTickTimeNanos() / 1_000_000.0;
        Runtime rt = Runtime.getRuntime();
        long now = System.currentTimeMillis();
        s.add(new ServerStats.Sample(now, ServerStats.tpsFromMspt(mspt), mspt,
                server.getPlayerCount(), (int) ((rt.totalMemory() - rt.freeMemory()) >> 20), (int) (rt.maxMemory() >> 20)), now);
        if (++statsSinceSave >= 10) {
            statsSinceSave = 0;
            writer.execute(s::save);
        }
    }

    /**
     * The server's mod jars (only the given mod ids; null = all but Minecraft and NeoForge). Empty when the mod list cannot be read.
     */
    private static List<ModChangelogs.Jar> serverJars(Set<String> only, boolean jarsOnly) {
        List<ModChangelogs.Jar> jars = new ArrayList<>();
        try {
            for (IModInfo m : ModList.get().getMods()) {
                if (only != null ? !only.contains(m.getModId()) : (m.getModId().equals("minecraft") || m.getModId().equals("neoforge")))
                    continue;
                Path file = null;
                try {
                    file = m.getOwningFile().getFile().getFilePath();
                } catch (RuntimeException ignored) {
                }
                if (jarsOnly && (file == null || !Files.isRegularFile(file)))
                    continue;   // dev folders and built-in mods have no jar
                String home = m.getModURL().map(Object::toString).orElse("");
                jars.add(new ModChangelogs.Jar(m.getModId(), file, home));
            }
        } catch (RuntimeException | LinkageError e) {
            return List.of();
        }
        return jars;
    }

    volatile long lastUpdateCheckTryMs;

    /**
     * Asks Modrinth which server mods have newer versions (writer thread). At most once a minute.
     */
    boolean checkModUpdates() {
        var mu = modUpdates;
        var mi = modInventory;
        IncidentWriter w = writer;
        long now = System.currentTimeMillis();
        if (mu == null || mi == null || w == null || now - lastUpdateCheckTryMs < 60_000) return false;
        lastUpdateCheckTryMs = now;
        var jars = serverJars(null, true);
        Map<String, String> versions = new HashMap<>(mi.serverMods());
        String game = net.minecraft.SharedConstants.getCurrentVersion().getName();
        w.execute(() -> {
            mu.check(jars, versions, "neoforge", game, System.currentTimeMillis(), cfg.modSource, curseForge);
            var j = mu.json();
            int n = 0;
            if (j.get("mods") instanceof JsonObject ms)
                for (var e : ms.entrySet()) if (e.getValue().getAsJsonObject().has("update")) n++;
            String where = switch (cfg.modSource) {
                case "modrinth" -> "Modrinth";
                case "curseforge" -> "CurseForge";
                default -> "Modrinth or CurseForge";
            };
            CrashForensics.LOGGER.info("[CrashForensics] mod updates: {} of {} mod jar(s) have a newer release on {}{}", n, jars.size(), where,
                    j.has("error") ? " (" + j.get("error").getAsString() + ")" : j.has("note") ? " (" + j.get("note").getAsString() + ")" : "");
        });
        return true;
    }

    /**
     * Compares the server's mods with the client pack on CurseForge on a thread of its own (the pack download may take a
     * while). False when one is running or ran less than a minute ago.
     */
    boolean compareClientPack() {
        var cp = clientPack;
        var mi = modInventory;
        long now = System.currentTimeMillis();
        if (cp == null || mi == null || now - lastPackTryMs < 60_000) return false;
        long since = packCompareSince.get();
        if (since != 0 && now - since < 10 * 60_000L) return false;   // one at a time (a stuck one is given up after 10 minutes)
        if (!packCompareSince.compareAndSet(since, now)) return false;
        lastPackTryMs = now;
        Map<Path, List<String>> byFile = new LinkedHashMap<>();
        for (ModChangelogs.Jar j : serverJars(null, true)) byFile.computeIfAbsent(j.file(), f -> new ArrayList<>()).add(j.modId());
        List<ClientPack.Jar> jars = new ArrayList<>();
        byFile.forEach((f, ids) -> jars.add(new ClientPack.Jar(ids, f)));
        String game = net.minecraft.SharedConstants.getCurrentVersion().getName(), neo = mi.serverMods().getOrDefault("neoforge", "");
        String setting = cfg.clientPack;
        CurseForge cf = curseForge;
        Thread t = new Thread(() -> {
            try {
                JsonObject before = cp.json();
                cp.compare(cf, setting, jars, game, neo, System.currentTimeMillis());
                JsonObject j = cp.json();
                if (!j.has("error") || j.get("errorMs").getAsLong() < now) {
                    List<String> fresh = ClientPack.newSince(before, j);
                    DiscordService d = discord;
                    if (!fresh.isEmpty() && d != null)
                        d.packChanges(j.get("pack") instanceof JsonObject pk && pk.has("name") ? pk.get("name").getAsString() : "", fresh);
                }
                if (j.has("error") && j.get("errorMs").getAsLong() >= now)
                    CrashForensics.LOGGER.warn("[CrashForensics] {}", j.get("error").getAsString());
                else
                    CrashForensics.LOGGER.info("[CrashForensics] client pack compared: {} same, {} other version(s), {} only in the pack, {} only on the server",
                            j.has("same") ? j.get("same").getAsInt() : 0, j.has("versions") ? j.getAsJsonArray("versions").size() : 0,
                            j.has("packOnly") ? j.getAsJsonArray("packOnly").size() : 0, j.has("serverOnly") ? j.getAsJsonArray("serverOnly").size() : 0);
            } finally {
                packCompareSince.set(0);
            }
        }, "CrashForensics-ClientPack");
        t.setDaemon(true);
        t.start();
        return true;
    }

    /**
     * Server thread at start: for mod changes without changelog info, collect the jars (cheap) and let the writer thread hash
     * them and ask Modrinth (or use the mods' homepages when the lookup is off or finds nothing).
     */
    private void lookUpModChangelogs() {
        var mh = modHistory;
        var mi = modInventory;
        if (mh == null || mi == null || writer == null) return;
        Map<String, String> current = mi.serverMods();
        Set<String> need = mh.needingInfo(current);
        if (need.isEmpty()) return;
        List<ModChangelogs.Jar> jars = serverJars(need, false);
        if (jars.isEmpty()) return;
        boolean online = cfg.modChangelogs;
        writer.execute(() -> {
            var info = ModChangelogs.lookup(jars, online, cfg.modSource, curseForge, m -> CrashForensics.LOGGER.info("[CrashForensics] {}", m));
            mh.annotate(current, info);
            long fromModrinth = info.values().stream().filter(o -> "modrinth".equals(o.get("source").getAsString())).count();
            CrashForensics.LOGGER.info("[CrashForensics] changelog links for {} of {} changed mod(s) ({} from Modrinth)", info.size(), jars.size(), fromModrinth);
        });
    }

    /**
     * What each server mod's mods.toml declares about other mods (not Minecraft, NeoForge or Java): needs, optional, incompatible.
     */
    private static JsonObject serverDependencies() {
        JsonObject out = new JsonObject();
        Set<String> platform = Set.of("minecraft", "neoforge", "java", "forge", "fml");
        try {
            for (IModInfo m : ModList.get().getMods()) {
                if (platform.contains(m.getModId())) continue;
                JsonArray a = new JsonArray();
                for (IModInfo.ModVersion d : m.getDependencies()) {
                    if (platform.contains(d.getModId()) || a.size() >= 50) continue;
                    JsonObject j = new JsonObject();
                    j.addProperty("mod", d.getModId());
                    j.addProperty("type", d.getType().name().toLowerCase(Locale.ROOT));
                    j.addProperty("versions", ModInventory.versionRangeText(String.valueOf(d.getVersionRange())));
                    j.addProperty("side", d.getSide().name().toLowerCase(Locale.ROOT));
                    d.getReason().ifPresent(r -> j.addProperty("reason", r.length() > 200 ? r.substring(0, 200) : r));
                    a.add(j);
                }
                if (!a.isEmpty()) out.add(m.getModId(), a);
            }
        } catch (RuntimeException | LinkageError e) {
            CrashForensics.LOGGER.warn("[CrashForensics] could not read the mods' dependencies: {}", e.toString());
        }
        return out;
    }

    /**
     * The issue tracker each mod declares in its mods.toml (issueTrackerURL), when it is a plain https address.
     */
    private static Map<String, String> issueTrackers() {
        Map<String, String> out = new HashMap<>();
        try {
            for (IModInfo m : ModList.get().getMods()) {
                try {
                    Optional<String> u = m.getOwningFile().getConfig().getConfigElement("issueTrackerURL");
                    String url = u.map(String::strip).orElse("");
                    if (url.matches("https://[^\\s\"'<>]{4,300}")) out.put(m.getModId(), url);
                } catch (RuntimeException ignored) {
                }
            }
        } catch (RuntimeException | LinkageError e) {
            CrashForensics.LOGGER.warn("[CrashForensics] could not read the mods' issue trackers: {}", e.toString());
        }
        return out;
    }

    /** "id version" for every loaded mod. */
    private static List<String> serverModList() {
        List<String> out = new ArrayList<>();
        try {
            for (IModInfo m : ModList.get().getMods()) out.add(m.getModId() + " " + m.getVersion());
        } catch (RuntimeException | LinkageError e) {
            CrashForensics.LOGGER.warn("[CrashForensics] could not read the mod list: {}", e.toString());
        }
        return out;
    }

    /**
     * Server thread. Anonymous baseline: where a random online player is and what block entities are around.
     */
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
            } catch (IOException e) {
                CrashForensics.LOGGER.warn("[CrashForensics] could not write control sample: {}", e.getMessage());
            }
        });
    }

    /**
     * Writer thread. Never touches game state.
     */
    private Set<String> regressionChecked;
    private boolean seedRegressions;

    /**
     * Writer thread: new incidents (the last 6 hours) whose cause was fixed before get a note and a Discord post. Each is
     * looked at once, as soon as its logs are analysed (or after 30 minutes without logs); the ones looked at are kept in
     * regressions-checked.json so a restart does not post again.
     */
    private void checkRegressions(List<IncidentView> crashes, long now) {
        Path f = root.resolve("regressions-checked.json");
        if (regressionChecked == null) {
            regressionChecked = new LinkedHashSet<>();
            boolean firstEver = !Files.isRegularFile(f);
            try {
                if (!firstEver && Files.size(f) < 500_000)
                    for (JsonElement e : JsonParser.parseString(Files.readString(f)).getAsJsonArray()) regressionChecked.add(e.getAsString());
            } catch (IOException | RuntimeException ignored) {
            }
            if (firstEver) crashes.forEach(v -> regressionChecked.add(v.id()));   // the incidents from before this check existed are old news
            seedRegressions = firstEver;
        }
        boolean changed = seedRegressions;
        seedRegressions = false;
        for (IncidentView v : crashes) {
            if (now - v.timeMs() > 6 * 3_600_000L || regressionChecked.contains(v.id())) continue;
            boolean analysed = incidentStore.counts(v.id()).logs() > 0;
            if (!analysed && now - v.timeMs() < 30 * 60_000L) continue;   // its logs may still come
            regressionChecked.add(v.id());
            changed = true;
            IncidentService.Regression reg = incidentService.regressionFor(v.id(), now);
            if (reg == null) continue;
            CrashForensics.LOGGER.warn("[CrashForensics] {} brings back a cause that was fixed before: {}", v.id(), reg.what());
            try {
                incidentService.addNote(v.id(), "CrashForensics", "Came back after being fixed: " + reg.what() + ". The fix then: " + reg.fixText());
            } catch (RuntimeException ignored) {
            }
            DiscordService d = discord;
            if (d != null) d.regression(reg);
        }
        if (changed) {
            while (regressionChecked.size() > 2000) regressionChecked.remove(regressionChecked.iterator().next());
            JsonArray a = new JsonArray();
            regressionChecked.forEach(a::add);
            try {
                SuspectsRunner.writeAtomic(f, a + "\n");
            } catch (IOException ignored) {
            }
        }
    }

    void refreshSuspects() {
        long now = System.currentTimeMillis();
        SuspectsRunner.Result r = SuspectsRunner.runFull(root, cfg, now, s -> CrashForensics.LOGGER.warn("[CrashForensics] {}", s));
        List<IncidentView> crashes = r.views().stream().filter(v -> !"report".equals(v.category())).toList();   // bug reports are not crashes
        try {
            JsonArray modAlerts = ModSuspects.compute(incidentStore, crashes, modInventory,
                    cfg.modAlertMinCount, cfg.suspectWindowDays, now);
            for (var el : modAlerts) {
                var m = el.getAsJsonObject();
                var fix = incidentService.bestFix("mod:" + m.get("mod").getAsString());
                if (fix != null) m.add("knownFix", fix);
            }
            r.report().add("modSuspects", modAlerts);
            checkRegressions(crashes, now);
            var spike = CrashSpike.check(crashes, now, cfg.spikeMinIncidents, cfg.spikeFactor);
            if (spike != null) {
                r.report().add("spike", spike);
                DiscordService d = discord;
                if (d != null && now - lastSpikePostMs > 2 * 3_600_000L) {
                    lastSpikePostMs = now;
                    d.spike(spike);
                }
                if (now - lastSpikeLogMs > 3_600_000L) {
                    lastSpikeLogMs = now;
                    CrashForensics.LOGGER.warn("[CrashForensics] crash spike: {} incidents in the last hour (normal {} per hour)", spike.get("lastHour"), spike.get("normalPerHour"));
                }
            }
            if (modInventory != null) {
                var systems = modInventory.envStats(crashes, now, 30);
                r.report().add("systems", systems);
                r.report().add("systemAlerts", ModInventory.envAlerts(systems));
            }
            mergeCrashReportSpots(r.report(), ClientSpots.compute(incidentStore, crashes, cfg.suspectWindowDays, now));
        } catch (RuntimeException ex) {
            CrashForensics.LOGGER.warn("[CrashForensics] mod alerts skipped: {}", ex.toString());
        }
        try {   // relations between everything recorded (see Connections)
            var mh = modHistory;
            var ch = configHistory;
            var lw = logWatch;
            var mi = modInventory;
            Set<String> modIds = new HashSet<>();
            if (mi != null) for (String m : mi.serverMods().keySet()) modIds.add(m.toLowerCase(Locale.ROOT));
            var conn = Connections.build(new Connections.Input(
                    r.views(), incidentService.causesFor(r.views()), incidentService::reportText,
                    mh == null ? null : mh.json(r.views(), now), ch == null ? null : ch.json(r.views(), now),
                    lw == null ? List.of() : lw.snapshot(), r.report(), modIds, dismissedConnections(), now));
            r.report().add("connections", conn.getAsJsonArray("relations"));
        } catch (RuntimeException ex) {
            CrashForensics.LOGGER.warn("[CrashForensics] connections skipped: {}", ex.toString());
        }
        republishSuspects(r.report());
        incidentViews = List.copyOf(r.views());
    }

    final Set<String> dismissedConn = ConcurrentHashMap.newKeySet();
    private volatile boolean dismissedConnLoaded;

    /**
     * Relations staff dismissed (crash-forensics/dismissed-connections.json, at most 2000).
     */
    Set<String> dismissedConnections() {
        if (!dismissedConnLoaded) {
            dismissedConnLoaded = true;
            try {
                Path f = root.resolve("dismissed-connections.json");
                if (Files.isRegularFile(f) && Files.size(f) < 200_000)
                    for (var e : JsonParser.parseString(Files.readString(f)).getAsJsonArray())
                        if (e.getAsString().matches("[0-9a-f]{8,16}")) dismissedConn.add(e.getAsString());
            } catch (IOException | RuntimeException e) {
                CrashForensics.LOGGER.warn("[CrashForensics] dismissed-connections.json could not be read");
            }
        }
        return dismissedConn;
    }

    void saveDismissedConnections() {
        JsonArray a = new JsonArray();
        dismissedConn.stream().limit(2000).forEach(a::add);
        try {
            SuspectsRunner.writeAtomic(root.resolve("dismissed-connections.json"), a + "\n");
        } catch (IOException e) {
            CrashForensics.LOGGER.warn("[CrashForensics] could not save dismissed-connections.json");
        }
    }

    /**
     * Crash reports that name a block entity or entity at exact coordinates: they strengthen the chunk alert there, or become
     * one of their own (fromCrashReports) when no player trail points at that chunk.
     */
    private static void mergeCrashReportSpots(JsonObject report, JsonArray spots) {
        if (spots.isEmpty()) return;
        JsonArray peaks = report.get("chunkPeaks") instanceof JsonArray a ? a : new JsonArray();
        for (var el : spots) {
            var s = el.getAsJsonObject();
            JsonObject hit = null;
            for (var pe : peaks) {
                if (pe instanceof JsonObject p && p.has("dim") && p.get("dim").getAsString().equals(s.get("dim").getAsString())
                        && p.get("cx").getAsInt() == s.get("cx").getAsInt() && p.get("cz").getAsInt() == s.get("cz").getAsInt()) {
                    hit = p;
                    break;
                }
            }
            if (hit == null) {
                hit = new JsonObject();
                for (String k : new String[]{"dim", "cx", "cz", "blockX", "blockZ", "players", "playerNames"})
                    hit.add(k, s.get(k).deepCopy());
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

    private JsonObject lastReport = new JsonObject();

    /**
     * Writer thread (and dismiss/restore calls, which are serialized through the writer). Dismissed suspects are hidden everywhere.
     */
    synchronized void republishSuspects(JsonObject report) {
        if (report != null) lastReport = report;
        var b = suspectBoard;
        if (b == null) return;
        b.setRaw(lastReport);
        JsonObject f = b.filtered();
        suspectsJson = new GsonBuilder().disableHtmlEscaping().create().toJson(f);
        if (report != null) alertSuspects(f);
    }

    /**
     * Writer thread. Alerts once per chunk, again only if more different players are involved.
     */
    private void alertSuspects(JsonObject report) {
        try {
            DiscordService d = discord;
            var peaks = report.get("chunkPeaks");
            if (!(peaks instanceof JsonArray arr)) return;
            for (var el : arr) {
                if (!(el instanceof JsonObject p)) continue;
                int players = p.get("players").getAsInt();
                boolean popular = p.has("popularArea") && p.get("popularArea").getAsBoolean();
                String k = p.get("dim").getAsString() + ":" + p.get("cx").getAsInt() + ":" + p.get("cz").getAsInt();
                Integer before = alertedSuspects.get(k);
                if (players < cfg.suspectMinPlayers || popular || (before != null && before >= players)) continue;
                alertedSuspects.put(k, players);
                if (!suspectBaselineDone || d == null) continue; // first pass after start is silent
                d.chunkAlert(p);
            }
            // player system alerts: once per group, again only when more incidents come in
            if (report.get("systemAlerts") instanceof JsonArray sys) {
                for (var el : sys) {
                    if (!(el instanceof JsonObject s)) continue;
                    String k = "sys:" + s.get("key").getAsString();
                    int count = s.get("incidents").getAsInt();
                    Integer before = alertedSuspects.get(k);
                    if (before != null && before >= count) continue;
                    alertedSuspects.put(k, count);
                    if (!suspectBaselineDone || d == null) continue;
                    d.systemAlert(s);
                }
            }
            // mod alerts: once per mod and kind, again only when the count grows
            if (report.get("modSuspects") instanceof JsonArray mods) {
                for (var el : mods) {
                    if (!(el instanceof JsonObject m)) continue;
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
        staffCheck = new StaffCheck(cfg.panelHelperPermission, cfg.panelHelperFallbackLevel, cfg.panelStaffPermission, cfg.panelStaffFallbackLevel, cfg.panelAdminPermission, cfg.panelAdminFallbackLevel, m -> CrashForensics.LOGGER.info("[CrashForensics] {}", m));
        staffCheck.init();
        links = new LinkStore(System::currentTimeMillis, root.resolve("staff-links.json"), m -> CrashForensics.LOGGER.warn("[CrashForensics] {}", m));
        Path keystore = cfg.panelTlsKeystore.isBlank() ? null : root.resolve(cfg.panelTlsKeystore).normalize();
        try {
            panel = PanelServer.start(new PanelServer.Config(cfg.panelBind, cfg.panelPort, cfg.panelAllowedHosts, cfg.panelPublicUrl,
                            cfg.panelSharedTokenActions, keystore, cfg.panelTlsKeystorePassword,
                            cfg.clientUploadEnabled, cfg.clientUploadMaxPerHour, cfg.clientUploadMaxKb),
                    new PanelBridge(this), links, incidentService, root.resolve("tokens.json"), m -> CrashForensics.LOGGER.info("[CrashForensics] panel: {}", m));
            CrashForensics.LOGGER.info("[CrashForensics] panel on {}://{}:{}/ (tokens in {}: panelToken = shared, adminToken = admin rights). Forward TCP port {} on your router to reach it from outside.",
                    panel.tls() ? "https" : "http", cfg.panelBind, panel.port(), root.resolve("tokens.json"), panel.port());
        } catch (IOException | RuntimeException ex) {
            panel = null;
            CrashForensics.LOGGER.warn("[CrashForensics] panel not started: {}", ex.getMessage());
        }
    }

    /**
     * Server thread: the in-game role of everyone with a personal panel link. Online players: the real check (LuckPerms or
     * op level). Offline: the op list; with LuckPerms the last role seen while they were online is kept (LuckPerms only knows
     * online players), and someone never seen online since the start keeps access only if the op list allows it.
     */
    void refreshPanelRoles() {
        LinkStore ls = links;
        StaffCheck sc = staffCheck;
        if (ls == null || sc == null || server == null) return;
        Set<UUID> holders = new HashSet<>();
        for (LinkStore.LinkInfo l : ls.links()) {
            holders.add(l.id());
            ServerPlayer p = server.getPlayerList().getPlayer(l.id());
            String role;
            if (p != null) {
                role = sc.isAdmin(p) ? "admin" : sc.isStaff(p) ? "staff" : sc.isHelper(p) ? "helper" : "none";
                panelRolesSeenOnline.add(l.id());
            } else if (sc.usesLuckPerms() && panelRolesSeenOnline.contains(l.id()))
                role = panelRoles.getOrDefault(l.id(), "none");
            else role = sc.offlineRole(server, l.id(), l.name());
            String before = panelRoles.put(l.id(), role);
            if (before != null && !before.equals(role))
                CrashForensics.LOGGER.info("[CrashForensics] panel access of {} is now: {}", l.name(), role.equals("none") ? "none (no longer helper or staff)" : role);
        }
        panelRoles.keySet().retainAll(holders);
    }

    /**
     * Server thread: records a bug report. With the player online: where they stand, their trail and the block entities
     * around them; otherwise just the text. At most 1 per 5 minutes and 10 per day per player (Refused otherwise).
     *
     * @return the incident's folder name
     */
    String recordReport(String name, String uuid, String text) {
        if (feed == null || writer == null) throw new Refused("CrashForensics is not active.");
        String clean = text == null ? "" : text.strip();
        if (clean.length() < 5) throw new Refused("Please describe the problem in a few words.");
        if (clean.length() > 1000) clean = clean.substring(0, 1000);
        ServerPlayer p = null;
        try {
            if (uuid != null && !uuid.isBlank()) p = server.getPlayerList().getPlayer(UUID.fromString(uuid));
        } catch (IllegalArgumentException ignored) {
        }
        if (p == null) p = server.getPlayerList().getPlayerByName(name);
        String key = (p != null ? p.getUUID().toString() : name).toLowerCase(Locale.ROOT);
        long now = System.currentTimeMillis();
        Deque<Long> times = reportTimes.computeIfAbsent(key, k -> new ArrayDeque<>());
        synchronized (times) {
            while (!times.isEmpty() && now - times.peekFirst() > 86_400_000L) times.pollFirst();
            if (!times.isEmpty() && now - times.peekLast() < 5 * 60_000L)
                throw new Refused("You sent a report less than 5 minutes ago. Please wait a moment.");
            if (times.size() >= 10) throw new Refused("You sent 10 reports today. Please ask staff directly.");
            times.addLast(now);
        }
        if (reportTimes.size() > 5000) reportTimes.clear();
        String who = p != null ? p.getGameProfile().getName() : name;
        String id = writer.newStem(now, who);
        PlayerTrail trail = p != null ? live.get(p.getUUID()) : null;
        PlayerTrail.Snapshot snap = trail == null ? null : trail.snapshot();
        JsonObject census = snap == null ? null : BlockEntityCensus.run(server, snap, cfg);
        double mspt = server.getAverageTickTimeNanos() / 1_000_000.0;
        JsonObject o = IncidentBuilder.buildReport(id, who, p != null ? p.getUUID().toString() : uuid, clean, snap, census, mspt,
                server.getPlayerCount(), now, p != null ? p.level().dimension().location().toString() : null,
                p != null ? p.getX() : 0, p != null ? p.getY() : 0, p != null ? p.getZ() : 0);
        writer.submit(id, o);
        final int tailLines = cfg.incidentLogTailLines;
        // the log tail and the suspects refresh run after the files the player sends with it (see reportFromOtherThread)
        writer.execute(() -> incidentService.attachServerLogTail(id, tailLines));
        writer.execute(this::refreshSuspects);
        DiscordService d = discord;
        if (d != null) d.touch(id);
        CrashForensics.LOGGER.info("[CrashForensics] bug report from {} -> incidents/{}/", who, id);
        return id;
    }

    /**
     * recordReport from an HTTP or Discord thread: runs it on the server thread and waits up to 10 s.
     */
    String reportFromOtherThread(String name, String uuid, String text) {
        MinecraftServer srv = server;
        if (srv == null) throw new Refused("The server is not running.");
        CompletableFuture<String> f = new CompletableFuture<>();
        srv.execute(() -> {
            try {
                f.complete(recordReport(name, uuid, text));
            } catch (RuntimeException e) {
                f.completeExceptionally(e);
            }
        });
        try {
            String id = f.get(10, TimeUnit.SECONDS);
            // the report is written on the writer thread: wait for it, so the files sent with it find it
            IncidentWriter w = writer;
            if (w != null && !w.awaitQueued(20_000))
                CrashForensics.LOGGER.warn("[CrashForensics] bug report {} is taking long to write; its files may not be attached", id);
            return id;
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Refused r) throw r;
            throw new Refused("The report could not be recorded.");
        } catch (TimeoutException e) {
            throw new Refused("The server is busy; try again in a moment.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Refused("Interrupted.");
        }
    }

    /**
     * Status changes of bug reports: tell the reporting players who are online (writer thread reads, server thread sends).
     */
    private void checkReportNotices() {
        var rn = reportNotices;
        IncidentWriter w = writer;
        if (rn == null || w == null || server == null || server.getPlayerCount() == 0) return;
        List<IncidentView> views = incidentViews;
        MinecraftServer srv = server;
        w.execute(() -> {
            var due = rn.due(views, incidentService::status, incidentService::playerFixText, System.currentTimeMillis());
            if (due.isEmpty()) return;
            srv.execute(() -> {
                for (var n : due) {
                    ServerPlayer sp = null;
                    try {
                        if (n.uuid() != null && !n.uuid().isBlank())
                            sp = srv.getPlayerList().getPlayer(UUID.fromString(n.uuid()));
                    } catch (IllegalArgumentException ignored) {
                    }
                    if (sp == null) sp = srv.getPlayerList().getPlayerByName(n.player());
                    if (sp == null) continue;   // told at their next join
                    sp.sendSystemMessage(Chat.line(switch (n.status()) {
                        case "resolved" -> Chat.Tone.OK;
                        case "investigating" -> Chat.Tone.WARN;
                        default -> Chat.Tone.INFO;
                    }, n.text()));
                    String id = n.incidentId(), st = n.status();
                    w.execute(() -> rn.markTold(id, st));
                }
            });
        });
    }

    private boolean isStaffNow(ServerPlayer p) {
        StaffCheck sc = staffCheck;
        return sc != null && sc.isStaff(p);
    }

    /**
     * Server thread, once a second: an immutable copy for the HTTP threads.
     */
    private void publishLive() {
        List<PanelHost.Who> who = new ArrayList<>();
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            if (who.size() >= 200) break;
            who.add(new PanelHost.Who(p.getUUID(), p.getGameProfile().getName(), isStaffNow(p)));
        }
        Runtime rt = Runtime.getRuntime();
        liveState = new PanelHost.Live(System.currentTimeMillis(), server.getAverageTickTimeNanos() / 1_000_000.0, List.copyOf(who),
                (int) ((rt.totalMemory() - rt.freeMemory()) >> 20), (int) (rt.maxMemory() >> 20), runStartMs);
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
                server.getCommands().performPrefixedCommand(p.createCommandSourceStack(), pc.command());
                CrashForensics.LOGGER.info("[CrashForensics] panel ran for {}: /{}", p.getGameProfile().getName(), pc.command());
            } catch (RuntimeException ex) {
                CrashForensics.LOGGER.warn("[CrashForensics] panel command failed: {}", ex.toString());
            }
        }
    }


    @SubscribeEvent
    public void onRegisterCommands(RegisterCommandsEvent e) {
        ForensicsCommands.register(e.getDispatcher(), new CommandServices(this));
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
     * Writer thread: mod and config changes older than the incident keep days are forgotten (0 = keep, up to their size limit).
     */
    private void pruneHistories() {
        int days = cfg.incidentRetentionDays;
        if (days <= 0) return;
        long cut = System.currentTimeMillis() - days * 86_400_000L;
        var mh = modHistory;
        var ch = configHistory;
        int n = (mh == null ? 0 : mh.prune(cut)) + (ch == null ? 0 : ch.prune(cut));
        if (n > 0)
            CrashForensics.LOGGER.info("[CrashForensics] {} mod/config change(s) older than {} days forgotten", n, days);
    }

    /**
     * Writer thread: compare the config files with the last look (at start, every 30 minutes and on /forensics reload).
     */
    private void checkConfigs() {
        var ch = configHistory;
        if (ch == null) return;
        int n = ch.check(System.currentTimeMillis());
        if (n > 0)
            CrashForensics.LOGGER.info("[CrashForensics] {} config file(s) changed since the last look (Mods tab, Config changes)", n);
    }

    /**
     * Reads config.json again and applies it (as /forensics reload does). deferPanelRestart: called from a panel request, so
     * a needed panel restart runs on the server thread a moment later instead of inside the request.
     */
    List<String> applyConfigFile(boolean deferPanelRestart) {
        List<String> out = new ArrayList<>();
        Consumer<String> warn = s -> CrashForensics.LOGGER.warn("[CrashForensics] {}", s);
        List<String> problems = new ArrayList<>();
        ForensicsConfig fresh = ForensicsConfig.tryLoad(root.resolve("config.json"), problems::add);
        if (fresh == null) {
            out.add("config.json: " + String.join("; ", problems));
            return out;
        }
        List<String> changed = cfg.differences(fresh);
        boolean panelChanged = changed.stream().anyMatch(n -> n.startsWith("panel") || n.startsWith("clientUpload"));
        List<String> needRestart = changed.stream().filter(n -> n.equals("enabled") || n.equals("statsHistoryHours")).map(ForensicsConfig::fileName).toList();
        cfg.copyFrom(fresh);
        feed.reloadFilter(warn);
        if (appender != null) appender.logWatch = cfg.logWatch ? logWatch : null;
        applyArchive();
        if (changed.isEmpty()) out.add("config.json: no changes.");
        else
            out.add("config.json: " + changed.size() + " setting(s) changed: " + String.join(", ", changed.stream().limit(10).map(ForensicsConfig::fileName).toList())
                    + (changed.size() > 10 ? ", ..." : ""));
        if (panelChanged) {
            Runnable restart = () -> {
                if (panel != null) {
                    panel.stop();
                    panel = null;
                }
                if (links != null) links.shutdown();
                startPanel();
            };
            if (deferPanelRestart) {
                MinecraftServer srv = server;
                new Thread(() -> {   // let the panel's answer go out first, then restart it on the server thread
                    try {
                        Thread.sleep(1500);
                    } catch (InterruptedException ignored) {
                    }
                    srv.execute(restart);
                }, "CrashForensics-PanelRestart").start();
                out.add("The panel restarts in a moment with the new settings: reload the page if it stops answering.");
            } else {
                restart.run();
                out.add(panel != null ? "Panel restarted with the new settings (personal links still work)." : "Panel is off now" + (cfg.panelEnabled ? " (it could not start: see the server log)." : "."));
            }
        }
        if (!needRestart.isEmpty()) out.add("Needs a server restart to take effect: " + String.join(", ", needRestart));
        return out;
    }

    static boolean sameValue(JsonElement a, JsonElement b) {
        if (a == null || b == null) return a == b;
        if (a.isJsonPrimitive() && b.isJsonPrimitive() && a.getAsJsonPrimitive().isNumber() && b.getAsJsonPrimitive().isNumber())
            return a.getAsDouble() == b.getAsDouble();
        if (a.isJsonPrimitive() && b.isJsonPrimitive() && a.getAsJsonPrimitive().isString() && b.getAsJsonPrimitive().isString())
            return a.getAsString().strip().equals(b.getAsString());
        return a.equals(b);
    }

    /**
     * /forensics reload (server thread): config.json, discord.json, rules.json and mod-rules.json. A broken config.json
     * changes nothing. Most settings apply at once (they are read live); the panel restarts itself if one of its settings
     * changed; the few that only work at start are named. Alerts are recalculated afterwards.
     */
    List<String> reloadAll() {
        if (writer != null) writer.execute(this::checkConfigs);
        List<String> out = new ArrayList<>();
        if (feed == null) {
            out.add("CrashForensics is not active.");
            return out;
        }
        Consumer<String> warn = s -> CrashForensics.LOGGER.warn("[CrashForensics] {}", s);
        out.addAll(applyConfigFile(false));
        DiscordService d = discord;
        if (d != null) {
            d.apply(DiscordSettings.loadOrCreate(root, null, warn));
            out.add("discord.json: " + d.statusLine());
        }
        var rs = RuleSet.load(root.resolve("rules.json"));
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

    /**
     * Server thread, once a minute: the log watch groups and checks its lines on the writer thread; new bad ones go to Discord (at most one post per 10 min).
     */
    private void drainLogWatch(long now) {
        var lw = logWatch;
        boolean post = cfg.logWatchDiscord && now - lastLogPostMs >= 10 * 60_000L;
        Path rules = root.resolve("rules.json");
        writer.execute(() -> {
            Analyzer a;
            try {
                a = new Analyzer(RuleSet.load(rules));
            } catch (RuntimeException e) {
                a = null;
            }
            var posts = lw.drain(a, now, post);
            DiscordService d = discord;
            if (!posts.isEmpty()) {
                if (post) lastLogPostMs = now;
                CrashForensics.LOGGER.info("[CrashForensics] server log: {} new problem(s) worth a look (Alerts, Server log)", posts.size());
                if (d != null) d.logProblems(posts);
            }
        });
    }

    /**
     * Server thread, every 10 s: feed the health watch; record what it reports as a Health incident.
     */
    private void checkHealth() {
        long now = System.currentTimeMillis();
        double mspt = server.getAverageTickTimeNanos() / 1_000_000.0;
        Runtime rt = Runtime.getRuntime();
        var p = new HealthWatch.Point(now, ServerStats.tpsFromMspt(mspt), mspt,
                (int) ((rt.totalMemory() - rt.freeMemory()) >> 20), (int) (rt.maxMemory() >> 20), server.getPlayerCount());
        boolean lagJustCaptured = lagWatch.lastCaptureMs() > 0 && now - lagWatch.lastCaptureMs() < 10 * 60_000L;
        JsonObject ev = healthWatch.check(p, stats.snapshot(), cfg.healthTpsDropSeconds, cfg.healthCooldownMinutes * 60_000L, lagJustCaptured);
        if (ev != null) recordHealth(ev);
        // CPU, garbage collection and stutter: spark's numbers when it is there, else Java's and the server's tick times
        double mean = tickWindows == 0 ? -1 : tickMeanSum / tickWindows, p95 = tickWindows == 0 ? -1 : tickP95Max, max = tickWindows == 0 ? -1 : tickMaxMax;
        tickMeanSum = 0;
        tickP95Max = 0;
        tickMaxMax = 0;
        tickWindows = 0;
        JsonObject sp = SparkLive.poll();
        sparkLive = sp;
        var rs = runtimeWatch.sampleJvm(now, mean, p95, max);
        if (sp != null) rs = new RuntimeWatch.Sample(rs.t(),
                sp.has("cpuProcess10s") ? sp.get("cpuProcess10s").getAsDouble() : rs.cpuProcess(), sp.has("cpuSystem1m") ? sp.get("cpuSystem1m").getAsDouble() : rs.cpuSystem(),
                rs.gcMs(), rs.gcCount(), sp.has("msptMean") ? sp.get("msptMean").getAsDouble() : rs.msptMean(),
                Math.max(rs.msptP95(), sp.has("msptP95") ? sp.get("msptP95").getAsDouble() : -1), Math.max(rs.msptMax(), sp.has("msptMax") ? sp.get("msptMax").getAsDouble() : -1), true);
        JsonObject rev = runtimeWatch.check(rs, cfg.healthCooldownMinutes * 60_000L);
        if (rev != null && cfg.runtimeWatch && ev == null) recordHealth(rev);
    }

    /**
     * Server thread: runs spark (if installed) for an incident and adds the link to it as a note. what = "profile" (the
     * profiler; slow ticks only when slowTicks) or "heap" (heap summary). incidentId may be null (a run started from the panel).
     *
     * @return false when spark is missing or already running
     */
    boolean sparkFor(String incidentId, String what, boolean slowTicks, String by) {
        if (!SparkBridge.installed()) return false;
        int secs = cfg.sparkProfileSeconds;
        boolean heap = what.equals("heap");
        Consumer<String> onLink = link -> {
            JsonObject r = new JsonObject();
            r.addProperty("what", heap ? "heap summary" : "profile (" + secs + " s" + (slowTicks ? ", slow ticks" : "") + ")");
            r.addProperty("link", link);
            r.addProperty("atMs", System.currentTimeMillis());
            r.addProperty("by", by);
            if (incidentId != null) r.addProperty("incident", incidentId);
            sparkRuns.addFirst(r);
            while (sparkRuns.size() > 10) sparkRuns.pollLast();
            IncidentWriter w = writer;
            if (incidentId == null || w == null) return;
            w.execute(() -> {
                try {
                    incidentService.addNote(incidentId, "spark", heap
                            ? "spark heap summary (what filled the memory when this was recorded): " + link
                            : "spark profile, " + secs + " s" + (slowTicks ? " of slow ticks" : "") + " from when this was recorded: " + link + "  (open it to see which mods and code took the time)");
                    DiscordService d = discord;
                    if (d != null) d.touch(incidentId);
                } catch (RuntimeException e) {
                    CrashForensics.LOGGER.warn("[CrashForensics] could not add the spark link to {}: {}", incidentId, e.toString());
                }
            });
        };
        Consumer<String> log = m -> CrashForensics.LOGGER.info("[CrashForensics] {}", m);
        return heap ? spark.heapSummary(server, onLink, log) : spark.profile(server, secs, slowTicks, onLink, log);
    }

    /**
     * Which spark run fits a health event: a profile for slow ticks and CPU, a heap summary for memory; null for others.
     */
    private static String sparkKind(String healthKind) {
        return switch (healthKind) {
            case "tps", "tick-spikes", "cpu-high" -> "profile";
            case "memory-spike", "memory-full", "memory-climb", "gc-pressure" -> "heap";
            default -> null;
        };
    }

    /**
     * Server thread, every 5 minutes: count entities per dimension and type (bounded); report a build-up with where it is.
     */
    private void checkEntities(long now) {
        Map<String, Integer> per = new HashMap<>();
        int scanned = 0;
        for (ServerLevel level : server.getAllLevels()) {
            String dim = level.dimension().location().toString();
            for (Entity en : level.getAllEntities()) {
                if (scanned++ >= 200_000) break;
                if (en instanceof ServerPlayer) continue;
                per.merge(EntityWatch.key(dim, LagWatch.typeOf(en)), 1, Integer::sum);
            }
        }
        JsonObject ev = entityWatch.check(new EntityWatch.Count(now, per));
        if (ev == null) return;
        String key = ev.get("key").getAsString();
        String dim = key.substring(0, key.indexOf('|')), type = key.substring(key.indexOf('|') + 1);
        // where they are: the chunks with the most of them, and the nearest online player to each
        Map<Long, int[]> byChunk = new HashMap<>();   // chunk -> {count, sumX, sumY, sumZ}
        for (ServerLevel level : server.getAllLevels()) {
            if (!level.dimension().location().toString().equals(dim)) continue;
            int n = 0;
            for (Entity en : level.getAllEntities()) {
                if (n++ >= 200_000) break;
                if (!LagWatch.typeOf(en).equals(type)) continue;
                int[] c = byChunk.computeIfAbsent(ChunkPos.asLong(en.chunkPosition().x, en.chunkPosition().z), x -> new int[4]);
                c[0]++;
                c[1] += (int) en.getX();
                c[2] += (int) en.getY();
                c[3] += (int) en.getZ();
            }
            JsonArray places = new JsonArray();
            byChunk.entrySet().stream().sorted((a, b) -> Integer.compare(b.getValue()[0], a.getValue()[0])).limit(5).forEach(en -> {
                int[] c = en.getValue();
                JsonObject pl = new JsonObject();
                int x = c[1] / c[0], y = c[2] / c[0], z = c[3] / c[0];
                pl.addProperty("cx", ChunkPos.getX(en.getKey()));
                pl.addProperty("cz", ChunkPos.getZ(en.getKey()));
                pl.addProperty("x", x);
                pl.addProperty("y", y);
                pl.addProperty("z", z);
                pl.addProperty("count", c[0]);
                ServerPlayer near = null;
                double best = Double.MAX_VALUE;
                for (ServerPlayer sp : level.players()) {
                    double d = sp.distanceToSqr(x, y, z);
                    if (d < best) {
                        best = d;
                        near = sp;
                    }
                }
                if (near != null) {
                    pl.addProperty("nearestPlayer", near.getGameProfile().getName());
                    pl.addProperty("distance", (int) Math.sqrt(best));
                }
                places.add(pl);
            });
            ev.add("places", places);
            ev.addProperty("dim", dim);
            ev.addProperty("type", type);
        }
        recordHealth(ev);
    }

    /**
     * A mass disconnect: who left, and what kind of disconnect each one's incident was (if recorded yet).
     */
    private JsonObject burstEvent(DisconnectBurst.Burst b) {
        JsonArray rows = new JsonArray();
        Map<String, Integer> kinds = new LinkedHashMap<>();
        for (String name : b.names()) {
            JsonObject r = new JsonObject();
            r.addProperty("name", name);
            for (IncidentView v : incidentViews) {
                if (v.name() != null && v.name().equalsIgnoreCase(name) && v.timeMs() >= b.fromMs() - 5_000 && v.timeMs() <= b.toMs() + 30_000) {
                    r.addProperty("incident", v.id());
                    r.addProperty("category", v.category());
                    kinds.merge(v.category(), 1, Integer::sum);
                    break;
                }
            }
            rows.add(r);
        }
        int timeouts = kinds.getOrDefault("timeout", 0) + kinds.getOrDefault("abrupt", 0);
        double mspt = server.getAverageTickTimeNanos() / 1_000_000.0;
        String why;
        if (timeouts * 2 >= b.names().size())
            why = " Most of them timed out or lost the connection: the server's network or the host (or a proxy in front of it) was cut off or overloaded for a moment, or the server itself froze.";
        else
            why = " Look at their incidents for the reasons; the same reason for everyone points to one common cause (the server, the network, or a mod's packet).";
        if (mspt > 50)
            why += String.format(Locale.ROOT, " The server is lagging right now (%.0f ms per tick), so a server stall is likely.", mspt);
        JsonObject ev = new JsonObject();
        ev.addProperty("kind", "mass-disconnect");
        ev.addProperty("title", b.names().size() + " players disconnected at once");
        ev.addProperty("explanation", String.format(Locale.ROOT, "%d of the %d players online left within %d seconds of each other. When many players drop together, the cause is almost never their own games.",
                b.names().size(), b.onlineBefore(), Math.max(1, Math.round((b.toMs() - b.fromMs()) / 1000.0))) + why);
        ev.addProperty("value", b.names().size() + " of " + b.onlineBefore() + " players");
        ev.add("disconnects", rows);
        return ev;
    }

    /**
     * Server thread: record a health event (from any of the watches) as a Health incident.
     */
    private void recordHealth(JsonObject ev) {
        if (inMaintenance()) return;   // planned downtime: mass disconnects, lag and memory use are expected
        if (feed == null || writer == null) return;
        long now = System.currentTimeMillis();
        double mspt = server.getAverageTickTimeNanos() / 1_000_000.0;
        JsonObject o = new JsonObject();
        o.addProperty("schema", 1);
        o.addProperty("time", Instant.ofEpochMilli(now).toString());
        o.add("player", new JsonObject());
        String kind = ev.get("kind").getAsString();
        o.addProperty("phase", kind);
        o.addProperty("category", "health");
        o.addProperty("reason", ev.get("title").getAsString() + ": " + ev.get("explanation").getAsString());
        o.addProperty("ambiguous", false);
        JsonObject srv = new JsonObject();
        srv.addProperty("msptAvg", Math.round(mspt * 10) / 10.0);
        srv.addProperty("playersOnline", server.getPlayerCount());
        o.add("server", srv);
        JsonArray names = new JsonArray();
        for (ServerPlayer sp : server.getPlayerList().getPlayers()) names.add(sp.getGameProfile().getName());
        o.add("playersOnline", names);
        o.add("health", ev);
        if (kind.equals("tps") && cfg.lagCapture) {   // what was around the players while TPS was low
            JsonObject lag = LagWatch.captureOnly(server, cfg, live::get, now, cfg.healthTpsDropSeconds * 1000L);
            if (lag != null) o.add("lag", lag);
        }
        String stem = writer.newStem(now, "health");
        o.addProperty("id", stem);
        writer.submit(stem, o);
        final int tailLines = cfg.incidentLogTailLines;
        writer.execute(() -> incidentService.attachServerLogTail(stem, tailLines));
        writer.execute(this::refreshSuspects);
        DiscordService d = discord;
        if (d != null) d.touch(stem);
        CrashForensics.LOGGER.info("[CrashForensics] health: {} -> incidents/{}/", ev.get("title").getAsString(), stem);
        String sk = sparkKind(kind);
        if (sk != null && cfg.sparkAutoProfile) sparkFor(stem, sk, !kind.equals("cpu-high"), "automatic");
    }

    /**
     * Server thread: a lag spike was captured (see LagWatch). Written and analysed like any incident.
     */
    private void recordLag(JsonObject incident) {
        if (inMaintenance()) return;
        String stem = writer.newStem(System.currentTimeMillis(), "lag");
        incident.addProperty("id", stem);
        writer.submit(stem, incident);
        final int tailLines = cfg.incidentLogTailLines;
        writer.execute(() -> incidentService.attachServerLogTail(stem, tailLines));
        writer.execute(this::refreshSuspects);
        DiscordService d = discord;
        if (d != null) d.touch(stem);
        CrashForensics.LOGGER.info("[CrashForensics] lag spike recorded -> incidents/{}/", stem);
        if (cfg.sparkAutoProfile) sparkFor(stem, "profile", true, "automatic");
    }

    /**
     * Archive settings into the store (at start and after /forensics reload).
     */
    private void applyArchive() {
        if (incidentStore != null)
            incidentStore.setArchive(cfg.archiveEnabled ? root.resolve("archive") : null, cfg.archiveMaxMb * 1024L * 1024L);
    }


    /**
     * The summary of the last `days` days, for the panel's Overview and the Discord digest. Any thread.
     */
    JsonObject digestJson(int days) {
        long now = System.currentTimeMillis();
        var mh = modHistory;
        var ch = configHistory;
        DiscordHost dh = new DiscordHost(this);
        return WeeklyDigest.build(incidentViews, incidentService,
                mh == null ? null : mh.json(incidentViews, now), ch == null ? null : ch.json(incidentViews, now), dh.suspects(), dh.healthLine(), days, now);
    }

    /**
     * Link to the incident page for the Discord post; null unless panelPublicUrl is set (the link carries no token).
     */
    String incidentLink(String id) {
        if (!cfg.panelEnabled || cfg.panelPublicUrl.isBlank()) return null;
        return cfg.panelPublicUrl.replaceAll("/+$", "") + "/#incident=" + id;
    }

    private void process(DisconnectFeed.Pending p) {
        if (inMaintenance()) {
            CrashForensics.LOGGER.debug("[CrashForensics] disconnect of {} during maintenance: not recorded", p.disconnect().name());
            return;
        }
        PlayerTrail trail = findTrail(p);
        PlayerTrail.Snapshot snap = trail == null ? null : trail.snapshot();
        JsonObject census = snap == null ? null : BlockEntityCensus.run(server, snap, cfg);
        double mspt = server.getAverageTickTimeNanos() / 1_000_000.0;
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

    static String key(String name) {
        return name.toLowerCase(Locale.ROOT);
    }
}
