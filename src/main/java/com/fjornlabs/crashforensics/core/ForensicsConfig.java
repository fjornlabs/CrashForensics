package com.fjornlabs.crashforensics.core;

import com.google.gson.*;

import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.function.Consumer;

/**
 * Plain-JSON config (crash-forensics/config.json). Hand-parsed on purpose: no reflection, no
 * dependency on NeoForge's config system, and no Minecraft classes, so it is usable from the
 * future shared analyzer module.
 */
public final class ForensicsConfig {
    /**
     * Regexes (full match, case-insensitive) for disconnect reasons that are NOT incidents.
     * Entries marked (log) were seen verbatim in the server's real logs; the others are vanilla
     * wording from memory. Staff can edit this list in config.json.
     */
    public static final List<String> DEFAULT_IGNORED = List.of(
            "Disconnected",                                   // (log) client quit
            "Server closed",                                  // (log) shutdown
            "Your player will be AFK",                        // (log) plugin kick
            "relog.*", "rejoin.*", "promoted",                // (log) staff/plugin kicks
            "Flying is not enabled on this server",           // (log) vanilla anti-fly kick
            "The server configs were updated.*",              // (log)
            "Incompatible client! Please use .*",             // (log) config-phase version mismatch
            "You are trying to connect to a server that is running NeoForge.*", // (log) vanilla client
            "Kicked by an operator.*",
            "You are banned from this server.*",
            "You are not white-listed on this server!",
            "The server is full!",
            "You logged in from another location",
            "You have been idle for too long!"
    );


    /**
     * The file is grouped into sections so the everyday settings are at the top and the tuning knobs are at the bottom.
     * {flat name used in the code, section, short key in the file}.
     */
    private static final String[][] LAYOUT = {
            {"enabled", "general", "enabled"}, {"statsHistoryHours", "general", "statsHistoryHours"}, {"incidentLogTailLines", "general", "serverLogLines"}, {"modChangelogs", "general", "modChangelogs"}, {"modUpdateCheck", "general", "modUpdates"}, {"modSource", "general", "modSource"}, {"clientPack", "general", "clientPack"}, {"incidentRetentionDays", "general", "keepDays"}, {"archiveEnabled", "general", "archiveOld"}, {"archiveMaxMb", "general", "archiveMaxMb"},
            {"panelEnabled", "panel", "enabled"}, {"panelPort", "panel", "port"}, {"panelPublicUrl", "panel", "publicUrl"}, {"panelBind", "panel", "bind"}, {"panelActionsEnabled", "panel", "actionsEnabled"},
            {"clientUploadEnabled", "clientUploads", "enabled"}, {"clientUploadMaxPerHour", "clientUploads", "maxPerHour"}, {"clientUploadMaxKb", "clientUploads", "maxKb"},
            {"healthWatch", "health", "enabled"}, {"healthTpsDropSeconds", "health", "tpsDropSeconds"}, {"healthCooldownMinutes", "health", "cooldownMinutes"},
            {"runtimeWatch", "watch", "cpuGcStutter"}, {"logWatch", "watch", "serverLog"}, {"logWatchDiscord", "watch", "serverLogToDiscord"}, {"sparkAutoProfile", "watch", "sparkAutoProfile"}, {"sparkProfileSeconds", "watch", "sparkProfileSeconds"},
            {"lagCapture", "lag", "enabled"}, {"lagMsptThreshold", "lag", "msptThreshold"}, {"lagSeconds", "lag", "seconds"}, {"lagCooldownMinutes", "lag", "cooldownMinutes"},
            {"serverCrashIncidents", "serverCrashes", "enabled"}, {"serverUncleanStopIncidents", "serverCrashes", "uncleanStops"},
            {"playerFixMessages", "players", "fixMessages"}, {"playerFixMessageDays", "players", "fixMessageDays"}, {"knownIssuesOnJoin", "players", "knownIssuesOnJoin"},
            {"panelStaffPermission", "permissions", "staffPermission"}, {"panelStaffFallbackLevel", "permissions", "staffOpLevel"}, {"panelAdminPermission", "permissions", "adminPermission"}, {"panelHelperPermission", "permissions", "helperPermission"}, {"panelHelperFallbackLevel", "permissions", "helperOpLevel"}, {"panelAdminFallbackLevel", "permissions", "adminOpLevel"},
            {"suspectMinPlayers", "detection", "suspectMinPlayers"}, {"suspectWindowDays", "detection", "suspectWindowDays"}, {"modAlertMinCount", "detection", "modAlertMinCount"}, {"spikeMinIncidents", "detection", "spikeMinIncidents"}, {"spikeFactor", "detection", "spikeFactor"}, {"ignoredReasons", "detection", "ignoredReasons"},
            {"maxIncidentFiles", "limits", "maxIncidentFiles"}, {"maxTotalKb", "limits", "maxTotalKb"}, {"cooldownSecondsPerPlayer", "limits", "cooldownSecondsPerPlayer"}, {"maxIncidentsPerMinute", "limits", "maxIncidentsPerMinute"}, {"discordMaxPerMinute", "limits", "discordMaxPerMinute"},
            {"actionLogMinutes", "tuning", "actionLogMinutes"}, {"trailChunkEntries", "tuning", "trailChunkEntries"}, {"trailPositionEntries", "tuning", "trailPositionEntries"}, {"positionSampleTicks", "tuning", "positionSampleTicks"},
            {"censusRadiusChunks", "tuning", "censusRadiusChunks"}, {"censusRecentChunks", "tuning", "censusRecentChunks"}, {"censusMaxChunks", "tuning", "censusMaxChunks"},
            {"networkErrorWindowMs", "tuning", "networkErrorWindowMs"}, {"controlSampleTicks", "tuning", "controlSampleTicks"}, {"maxControlLines", "tuning", "maxControlLines"},
            {"panelTlsKeystore", "panelAdvanced", "tlsKeystore"}, {"panelTlsKeystorePassword", "panelAdvanced", "tlsKeystorePassword"}, {"panelAllowedHosts", "panelAdvanced", "allowedHosts"},
            {"panelSharedTokenActions", "panelAdvanced", "sharedTokenActions"}, {"panelLongLinkDays", "panelAdvanced", "longLinkDays"}, {"panelTeleportSafe", "panelAdvanced", "teleportSafe"},
    };

    private static final String[][] SECTION_ABOUT = {
            {"general", "Main switch, how many server log lines are attached to each incident (0 = none), how many days incidents are kept (0 = forever), whether incidents removed by keepDays or the size limits are first zipped into crash-forensics/archive (archiveOld, at most archiveMaxMb in total) and how many hours of TPS/memory history the Overview charts keep (0 = live only). modChangelogs = when the mods change, find each new version's changelog: the jar's checksum is looked up on Modrinth (api.modrinth.com; only the checksum is sent), otherwise the homepage the mod declares is linked. modUpdates = twice a day, look up on Modrinth which server mods have a newer version for this Minecraft version and loader (only the jars' checksums are sent; nothing is downloaded); listed in the Mods tab. modSource = where mod updates and changelogs are looked up: modrinth, curseforge or both (with a CurseForge key, CurseForge is preferred and Modrinth covers the mods CurseForge does not know); CurseForge needs a free API key from console.curseforge.com, entered in the panel's Settings, General (stored in crash-forensics/curseforge.json). clientPack = the client modpack players download from CurseForge (its page, e.g. https://www.curseforge.com/minecraft/modpacks/name, or its project id; a link to one file, .../files/123, pins that version, otherwise the newest is used): its mods are compared with the server's in the Mods tab, right after it is changed in Settings, twice a day and on demand (needs the CurseForge API key; only the pack's manifest is read, nothing is installed). Empty = off."},
            {"panel", "The web panel. port = the port staff open (must be reachable), publicUrl = the address used in /forensics panel links and Discord posts, bind = which network interface to listen on, actionsEnabled = false makes the panel read-only."},
            {"clientUploads", "Accept crash reports sent by the client companion mod (on by default; only the upload token opens it). maxPerHour is per remote address, maxKb is the biggest accepted upload."},
            {"health", "Health watch: learns what is normal for this server from the stats history and records a Health incident when TPS stays clearly below normal for tpsDropSeconds, memory use spikes far above normal, memory stays nearly full (an out-of-memory crash is near) or keeps climbing for hours (a leak). Each kind at most once per cooldownMinutes."},
            {"watch", "Watching the running server, not only after a crash. cpuGcStutter = record a Health incident when the server uses all the CPU for 2 minutes, loses much time to garbage collection (memory clean-up pauses), or stutters (some ticks very slow while the average looks fine); uses spark's numbers when spark is installed, else Java's own. serverLog = read the server log as it is written: errors and warnings are grouped (the same message with other numbers counts as one), checked against the analyzer rules every minute, and listed in the panel (Alerts, Server log); serverLogToDiscord = post new errors that match a rule of high or critical severity, or that repeat a lot, to the alert channel (at most one post per 10 minutes). sparkAutoProfile = with the spark mod installed, take a spark profile of sparkProfileSeconds when TPS drops, the server stutters or uses all the CPU, and a heap summary when memory runs short; the link is added to the incident."},
            {"lag", "Lag spike capture: when the tick time stays at or above msptThreshold (100 = 10 TPS) for the given seconds, record a Lag incident with the block entities and entities around every player and the entity counts per dimension. Then wait cooldownMinutes before the next one."},
            {"serverCrashes", "At each start, turn new server crash reports (crash-reports/*-server.txt and *-fml.txt) into incidents, with the end of that run's server log attached. uncleanStops = also create one when the last run ended without a clean stop and without a crash report (killed, out of memory, host restart)."},
            {"players", "fixMessages = when a player joins after a crash that matches a fix staff recorded (and marked \"tell players\"), tell them that fix in chat, once per incident; fixMessageDays = only for crashes at most this many days old. knownIssuesOnJoin = when there are known issues (fixes marked \"tell players\" that worked in the last 7 days), tell players about /knownissues when they join, at most once a day."},
            {"permissions", "Who counts as helper, staff or admin: players with the LuckPerms permission node, or (without LuckPerms, or when the node is not set) operators of at least the given op level. Helpers may view the panel, add notes and logs and ask players for logs; staff may do everything else; admins also manage other people's panel access."},
            {"detection", "suspectMinPlayers = how many different players must be affected before a chunk is flagged; suspectWindowDays = how far back incidents count; modAlertMinCount = in how many different incidents a mod must be blamed (or how many different affected players must share the same mod difference) before it becomes a mod alert; spikeMinIncidents and spikeFactor = a crash spike alert needs at least this many incidents in one hour and this many times the normal hourly rate; ignoredReasons = disconnect messages that are NOT incidents (regular expressions)."},
            {"limits", "Safety limits so the mod can never fill the disk or flood Discord. Rarely needs changing."},
            {"tuning", "How much detail is recorded about the world around a player. Defaults are fine; raise only if incidents lack context. actionLogMinutes = how many minutes of what each player did (blocks placed and broken, items used, containers opened, commands without their arguments, chat without its text...) are kept with their incident; 0 = off."},
            {"panelAdvanced", "HTTPS keystore, extra allowed Host names (behind a proxy), whether the shared token may add notes/logs, personal link lifetime in days, safe teleports."},
    };

    private static JsonObject flatten(JsonObject o) {
        JsonObject flat = new JsonObject();
        for (String[] m : LAYOUT) {
            JsonElement sec = o.get(m[1]);
            if (sec != null && sec.isJsonObject() && sec.getAsJsonObject().has(m[2]))
                flat.add(m[0], sec.getAsJsonObject().get(m[2]));
        }
        return flat;
    }

    private static JsonObject group(JsonObject flat) {
        JsonObject out = new JsonObject();
        out.addProperty("_readme", "CrashForensics settings. Everyday settings are at the top; 'limits', 'tuning' and 'panelAdvanced' rarely need changes. Keys starting with _ are notes and are ignored. After editing, run /forensics reload (only general.enabled and general.statsHistoryHours need a server restart).");
        for (String[] sa : SECTION_ABOUT) {
            JsonObject sec = new JsonObject();
            sec.addProperty("_about", sa[1]);
            for (String[] m : LAYOUT) if (m[1].equals(sa[0]) && flat.has(m[0])) sec.add(m[2], flat.get(m[0]));
            out.add(sa[0], sec);
        }
        return out;
    }

    public boolean enabled = true;
    public int maxIncidentFiles = 200;
    public int maxTotalKb = 204_800;                // all incident folders together, including attached logs
    public int actionLogMinutes = 5;
    public int trailChunkEntries = 64;
    public int trailPositionEntries = 30;
    public int positionSampleTicks = 100;
    public int cooldownSecondsPerPlayer = 60;
    public int maxIncidentsPerMinute = 10;
    public int censusRadiusChunks = 2;
    public int censusRecentChunks = 8;
    public int censusMaxChunks = 64;
    public int networkErrorWindowMs = 3_000;
    public int controlSampleTicks = 12_000;
    public int maxControlLines = 500;
    public int suspectMinPlayers = 2;
    public int suspectWindowDays = 30;
    public int modAlertMinCount = 2;
    public int spikeMinIncidents = 5;
    public int spikeFactor = 3;
    public boolean playerFixMessages = true;
    public boolean modChangelogs = true;
    public boolean modUpdateCheck = true;
    public String modSource = "both";
    public String clientPack = "";
    public boolean serverCrashIncidents = true;
    public boolean lagCapture = true;
    public boolean healthWatch = true;
    public boolean runtimeWatch = true;
    public boolean logWatch = true;
    public boolean logWatchDiscord = true;
    public boolean sparkAutoProfile = true;
    public int sparkProfileSeconds = 30;
    public int healthTpsDropSeconds = 60;
    public int healthCooldownMinutes = 30;
    public boolean archiveEnabled = true;
    public int archiveMaxMb = 500;
    public int lagMsptThreshold = 100;
    public int lagSeconds = 10;
    public int lagCooldownMinutes = 15;
    public boolean serverUncleanStopIncidents = true;
    public int playerFixMessageDays = 7;
    public boolean knownIssuesOnJoin = true;
    public int discordMaxPerMinute = 5;
    public int incidentLogTailLines = 50;           // last N lines of the server log are attached to each new incident and analyzed; 0 = off
    public int statsHistoryHours = 24;              // TPS / memory / player samples (one per minute) kept for the Overview charts; 0 = in memory only
    public int incidentRetentionDays = 60;          // incident folders older than this are deleted (folders with staff notes are kept); 0 = never
    public boolean panelEnabled = true;
    public String panelBind = "0.0.0.0";            // all interfaces, so port forwarding works. "127.0.0.1" = this machine only
    public int panelPort = 8765;
    public boolean clientUploadEnabled = true;      // accept crash data from the companion mod at POST /api/client-upload (needs the panel; uploadToken in tokens.json)
    public int clientUploadMaxPerHour = 6;          // accepted uploads per remote address per hour
    public int clientUploadMaxKb = 4096;            // largest accepted upload body
    public boolean panelSharedTokenActions = true;  // the shared token may analyze, add notes/logs/ticket links (as "staff"); it can never teleport
    public String panelTlsKeystore = "";             // file in crash-forensics/ (PKCS12) to serve HTTPS; blank = plain HTTP
    public String panelTlsKeystorePassword = "";
    public List<String> panelAllowedHosts = new ArrayList<>(); // extra Host names, only when behind a proxy
    public boolean panelActionsEnabled = true;      // false = panel is read-only
    public String panelPublicUrl = "";              // address staff open, e.g. https://panel.example.com (for /forensics panel links)
    public String panelStaffPermission = "crashforensics.staff"; // LuckPerms node: ALL /forensics commands and the panel
    public int panelStaffFallbackLevel = 2;         // operators at this level count as staff without the node
    public String panelAdminPermission = "crashforensics.admin"; // LuckPerms node: also revoke/list other people's panel access
    public String panelHelperPermission = "crashforensics.helper";
    public int panelHelperFallbackLevel = 1;
    public int panelAdminFallbackLevel = 3;         // operators at this level count as admin without the node
    public boolean panelTeleportSafe = true;        // true: land on solid ground (spreadplayers). false: plain tp at the same height
    public int panelLongLinkDays = 90;              // personal links (/forensics panel); 0 = never expire
    public List<String> ignoredReasons = new ArrayList<>(DEFAULT_IGNORED);

    /**
     * Reads every known key (sectioned or old flat names) of one parsed config.json into c.
     */
    private static void read(ForensicsConfig c, JsonObject root) {
        JsonObject o = flatten(root);
        c.enabled = bool(o, "enabled", c.enabled);
        c.maxIncidentFiles = num(o, "maxIncidentFiles", c.maxIncidentFiles);
        c.maxTotalKb = num(o, "maxTotalKb", c.maxTotalKb);
        c.actionLogMinutes = num(o, "actionLogMinutes", c.actionLogMinutes);
        c.trailChunkEntries = num(o, "trailChunkEntries", c.trailChunkEntries);
        c.trailPositionEntries = num(o, "trailPositionEntries", c.trailPositionEntries);
        c.positionSampleTicks = num(o, "positionSampleTicks", c.positionSampleTicks);
        c.cooldownSecondsPerPlayer = num(o, "cooldownSecondsPerPlayer", c.cooldownSecondsPerPlayer);
        c.maxIncidentsPerMinute = num(o, "maxIncidentsPerMinute", c.maxIncidentsPerMinute);
        c.censusRadiusChunks = num(o, "censusRadiusChunks", c.censusRadiusChunks);
        c.censusRecentChunks = num(o, "censusRecentChunks", c.censusRecentChunks);
        c.censusMaxChunks = num(o, "censusMaxChunks", c.censusMaxChunks);
        c.networkErrorWindowMs = num(o, "networkErrorWindowMs", c.networkErrorWindowMs);
        c.controlSampleTicks = num(o, "controlSampleTicks", c.controlSampleTicks);
        c.maxControlLines = num(o, "maxControlLines", c.maxControlLines);
        c.suspectMinPlayers = num(o, "suspectMinPlayers", c.suspectMinPlayers);
        c.suspectWindowDays = num(o, "suspectWindowDays", c.suspectWindowDays);
        c.modAlertMinCount = num(o, "modAlertMinCount", c.modAlertMinCount);
        c.spikeMinIncidents = num(o, "spikeMinIncidents", c.spikeMinIncidents);
        c.spikeFactor = num(o, "spikeFactor", c.spikeFactor);
        c.playerFixMessages = bool(o, "playerFixMessages", c.playerFixMessages);
        c.modChangelogs = bool(o, "modChangelogs", c.modChangelogs);
        c.modUpdateCheck = bool(o, "modUpdateCheck", c.modUpdateCheck);
        c.modSource = str(o, "modSource", c.modSource);
        c.clientPack = str(o, "clientPack", c.clientPack);
        c.serverCrashIncidents = bool(o, "serverCrashIncidents", c.serverCrashIncidents);
        c.lagCapture = bool(o, "lagCapture", c.lagCapture);
        c.healthWatch = bool(o, "healthWatch", c.healthWatch);
        c.runtimeWatch = bool(o, "runtimeWatch", c.runtimeWatch);
        c.logWatch = bool(o, "logWatch", c.logWatch);
        c.logWatchDiscord = bool(o, "logWatchDiscord", c.logWatchDiscord);
        c.sparkAutoProfile = bool(o, "sparkAutoProfile", c.sparkAutoProfile);
        c.sparkProfileSeconds = num(o, "sparkProfileSeconds", c.sparkProfileSeconds);
        c.healthTpsDropSeconds = num(o, "healthTpsDropSeconds", c.healthTpsDropSeconds);
        c.healthCooldownMinutes = num(o, "healthCooldownMinutes", c.healthCooldownMinutes);
        c.archiveEnabled = bool(o, "archiveEnabled", c.archiveEnabled);
        c.archiveMaxMb = num(o, "archiveMaxMb", c.archiveMaxMb);
        c.lagMsptThreshold = num(o, "lagMsptThreshold", c.lagMsptThreshold);
        c.lagSeconds = num(o, "lagSeconds", c.lagSeconds);
        c.lagCooldownMinutes = num(o, "lagCooldownMinutes", c.lagCooldownMinutes);
        c.serverUncleanStopIncidents = bool(o, "serverUncleanStopIncidents", c.serverUncleanStopIncidents);
        c.playerFixMessageDays = num(o, "playerFixMessageDays", c.playerFixMessageDays);
        c.knownIssuesOnJoin = bool(o, "knownIssuesOnJoin", c.knownIssuesOnJoin);
        c.discordMaxPerMinute = num(o, "discordMaxPerMinute", c.discordMaxPerMinute);
        c.incidentLogTailLines = num(o, "incidentLogTailLines", c.incidentLogTailLines);
        c.incidentRetentionDays = num(o, "incidentRetentionDays", c.incidentRetentionDays);
        c.statsHistoryHours = num(o, "statsHistoryHours", c.statsHistoryHours);
        c.panelEnabled = bool(o, "panelEnabled", c.panelEnabled);
        c.panelBind = str(o, "panelBind", c.panelBind);
        c.panelPort = num(o, "panelPort", c.panelPort);
        c.clientUploadEnabled = bool(o, "clientUploadEnabled", c.clientUploadEnabled);
        c.clientUploadMaxPerHour = Math.max(1, Math.min(100, num(o, "clientUploadMaxPerHour", c.clientUploadMaxPerHour)));
        c.clientUploadMaxKb = Math.max(64, Math.min(16384, num(o, "clientUploadMaxKb", c.clientUploadMaxKb)));
        c.panelSharedTokenActions = bool(o, "panelSharedTokenActions", c.panelSharedTokenActions);
        c.panelTlsKeystore = str(o, "panelTlsKeystore", c.panelTlsKeystore);
        c.panelTlsKeystorePassword = str(o, "panelTlsKeystorePassword", c.panelTlsKeystorePassword);
        c.panelActionsEnabled = bool(o, "panelActionsEnabled", c.panelActionsEnabled);
        c.panelPublicUrl = str(o, "panelPublicUrl", c.panelPublicUrl);
        c.panelStaffPermission = str(o, "panelStaffPermission", c.panelStaffPermission);
        c.panelStaffFallbackLevel = num(o, "panelStaffFallbackLevel", c.panelStaffFallbackLevel);
        c.panelAdminPermission = str(o, "panelAdminPermission", c.panelAdminPermission);
        c.panelHelperPermission = str(o, "panelHelperPermission", c.panelHelperPermission);
        c.panelHelperFallbackLevel = num(o, "panelHelperFallbackLevel", c.panelHelperFallbackLevel);
        c.panelAdminFallbackLevel = num(o, "panelAdminFallbackLevel", c.panelAdminFallbackLevel);
        c.panelLongLinkDays = num(o, "panelLongLinkDays", c.panelLongLinkDays);
        c.panelTeleportSafe = bool(o, "panelTeleportSafe", c.panelTeleportSafe);
        JsonElement ph = o.get("panelAllowedHosts");
        if (ph != null && ph.isJsonArray()) {
            List<String> hs = new ArrayList<>();
            for (JsonElement e : ph.getAsJsonArray()) if (e.isJsonPrimitive()) hs.add(e.getAsString());
            c.panelAllowedHosts = hs;
        }
        JsonElement b = o.get("ignoredReasons");
        if (b != null && b.isJsonArray()) {
            List<String> list = new ArrayList<>();
            for (JsonElement e : b.getAsJsonArray()) {
                if (e.isJsonPrimitive()) list.add(e.getAsString());
            }
            c.ignoredReasons = list;
        }
    }

    /**
     * For /forensics reload: the file parsed and clamped, or null if it is missing or broken (then nothing must change).
     * Unlike loadOrCreate it never writes the file.
     */
    public static ForensicsConfig tryLoad(Path file, Consumer<String> warn) {
        try {
            if (!Files.isRegularFile(file)) {
                warn.accept("config.json not found");
                return null;
            }
            ForensicsConfig c = new ForensicsConfig();
            read(c, JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject());
            c.clamp();
            return c;
        } catch (IOException | RuntimeException e) {
            warn.accept("config.json has an error (" + e.getMessage() + "); nothing was changed");
            return null;
        }
    }

    /**
     * Copies every setting of other into this object, so everything holding this config sees the new values.
     */
    public void copyFrom(ForensicsConfig other) {
        try {
            for (Field f : ForensicsConfig.class.getFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                Object v = f.get(other);
                f.set(this, v instanceof List<?> l ? new ArrayList<>(l) : v);
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    // ------------------------------------------------------------------ the panel's Settings tab

    /**
     * Sections the panel shows but never changes: who may reach the panel and who counts as staff stay file-only.
     */
    private static final Set<String> LOCKED_SECTIONS = Set.of("panel", "panelAdvanced", "permissions");
    /**
     * In a locked section but harmless to change from the panel: only the address used in links.
     */
    private static final Set<String> UNLOCKED = Set.of("panelPublicUrl");
    /**
     * Not shown: the old webhook section, the main switch (turning the mod off from its own panel) and the list with its own editor.
     */
    private static final Set<String> HIDDEN = Set.of("enabled", "ignoredReasons");
    private static final Set<String> SECRET = Set.of("panelTlsKeystorePassword");
    /**
     * Text settings that only allow a few values (shown as a list in the panel).
     */
    private static final Map<String, List<String>> CHOICES = Map.of("modSource", List.of("both", "modrinth", "curseforge"));
    private static final Set<String> RESTART = Set.of("statsHistoryHours");

    /**
     * Every setting, grouped like config.json: {sections:[{name, about, locked, fields:[{name, key, type, value, default, restart?}]}]}.
     */
    public JsonObject schema() {
        ForensicsConfig def = new ForensicsConfig();
        JsonObject out = new JsonObject();
        JsonArray secs = new JsonArray();
        for (String[] sa : SECTION_ABOUT) {
            if (sa[0].equals("discord")) continue;
            JsonObject s = new JsonObject();
            s.addProperty("name", sa[0]);
            s.addProperty("about", sa[1]);
            boolean locked = LOCKED_SECTIONS.contains(sa[0]);
            if (locked) s.addProperty("locked", true);
            JsonArray fields = new JsonArray();
            for (String[] m : LAYOUT) {
                if (!m[1].equals(sa[0]) || HIDDEN.contains(m[0])) continue;
                try {
                    Field f = ForensicsConfig.class.getField(m[0]);
                    JsonObject j = new JsonObject();
                    j.addProperty("name", m[0]);
                    j.addProperty("key", m[2]);
                    Class<?> ty = f.getType();
                    String type = ty == boolean.class ? "boolean" : ty == int.class || ty == long.class ? "int" : ty == double.class ? "number" : ty == String.class ? "text" : "list";
                    j.addProperty("type", type);
                    if (SECRET.contains(m[0])) {
                        j.addProperty("secret", true);
                        j.addProperty("set", f.get(this) != null && !f.get(this).toString().isEmpty());
                    } else {
                        j.add("value", value(f.get(this)));
                        j.add("default", value(f.get(def)));
                    }
                    if (RESTART.contains(m[0])) j.addProperty("restart", true);
                    if (CHOICES.containsKey(m[0])) {
                        JsonArray ch = new JsonArray();
                        CHOICES.get(m[0]).forEach(ch::add);
                        j.add("options", ch);
                    }
                    if (locked && !UNLOCKED.contains(m[0])) j.addProperty("locked", true);
                    fields.add(j);
                } catch (ReflectiveOperationException e) { /* not a field: skip */ }
            }
            s.add("fields", fields);
            if (fields.size() > 0) secs.add(s);
        }
        out.add("sections", secs);
        return out;
    }

    private static JsonElement value(Object v) {
        if (v == null) return new JsonPrimitive("");
        if (v instanceof Boolean b) return new JsonPrimitive(b);
        if (v instanceof Number n) return new JsonPrimitive(n);
        if (v instanceof List<?> l) {
            JsonArray a = new JsonArray();
            for (Object x : l) a.add(String.valueOf(x));
            return a;
        }
        return new JsonPrimitive(v.toString());
    }

    /**
     * Writes panel edits ({field name: value}) into config.json. Only shown, unlocked settings; each value must have the
     * setting's type. Everything else in the file stays as it is. Throws IllegalArgumentException with a message for staff.
     */
    public static void writeEdits(Path file, JsonObject edits) throws IOException {
        JsonObject root = Files.isRegularFile(file) ? JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject() : new JsonObject();
        for (var e : edits.entrySet()) {
            String name = e.getKey();
            String[] m = null;
            for (String[] x : LAYOUT) if (x[0].equals(name)) m = x;
            if (m == null || HIDDEN.contains(name) || (LOCKED_SECTIONS.contains(m[1]) && !UNLOCKED.contains(name)) || SECRET.contains(name))
                throw new IllegalArgumentException(name + " cannot be changed from the panel.");
            if (name.equals("panelPublicUrl") && e.getValue().isJsonPrimitive() && !e.getValue().getAsString().isBlank()
                    && !e.getValue().getAsString().strip().matches("https?://[A-Za-z0-9.\\-]+(:\\d{1,5})?(/[^\\s]*)?"))
                throw new IllegalArgumentException("panel.publicUrl must be an address like https://panel.example.com or http://203.0.113.5:8000.");
            Field f;
            try {
                f = ForensicsConfig.class.getField(name);
            } catch (NoSuchFieldException ex) {
                throw new IllegalArgumentException("Unknown setting " + name + ".");
            }
            JsonElement v = e.getValue();
            Class<?> ty = f.getType();
            JsonElement clean;
            try {
                if (ty == boolean.class) clean = new JsonPrimitive(v.getAsBoolean());
                else if (ty == int.class) {
                    double d = v.getAsDouble();
                    if (d != Math.rint(d) || Math.abs(d) > 1e9) throw new NumberFormatException();
                    clean = new JsonPrimitive((int) d);
                } else if (ty == long.class) clean = new JsonPrimitive(v.getAsLong());
                else if (ty == double.class) {
                    double d = v.getAsDouble();
                    if (Double.isNaN(d) || Double.isInfinite(d)) throw new NumberFormatException();
                    clean = new JsonPrimitive(d);
                } else if (ty == String.class) {
                    String s = v.getAsString().strip();
                    if (s.length() > 500 || s.contains("\n")) throw new NumberFormatException();
                    clean = new JsonPrimitive(s);
                } else throw new IllegalArgumentException(fileName(name) + " cannot be changed from the panel.");
            } catch (RuntimeException ex) {
                if (ex instanceof IllegalArgumentException iae && !(ex instanceof NumberFormatException)) throw iae;
                throw new IllegalArgumentException(fileName(name) + ": not a valid " + (ty == boolean.class ? "on/off value" : ty == String.class ? "text" : ty == int.class ? "whole number" : "number") + ".");
            }
            if (root.get(m[1]) instanceof JsonObject sec) sec.add(m[2], clean);
            else {
                JsonObject sec = new JsonObject();
                sec.add(m[2], clean);
                root.add(m[1], sec);
            }
        }
        SuspectsRunner.writeAtomic(file, new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(root) + "\n");
    }

    /**
     * The name a setting has in config.json, e.g. "panel.port" for panelPort.
     */
    public static String fileName(String field) {
        for (String[] m : LAYOUT) if (m[0].equals(field)) return m[1] + "." + m[2];
        return field;
    }

    /**
     * Names of the settings that differ from other (field names, as in the code).
     */
    public List<String> differences(ForensicsConfig other) {
        List<String> out = new ArrayList<>();
        try {
            for (Field f : ForensicsConfig.class.getFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (!Objects.equals(f.get(this), f.get(other))) out.add(f.getName());
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
        return out;
    }

    public static ForensicsConfig loadOrCreate(Path file, Consumer<String> warn) {
        ForensicsConfig c = new ForensicsConfig();
        boolean parsedOk = true;
        if (Files.isRegularFile(file)) {
            try {
                read(c, JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject());
            } catch (IOException | RuntimeException e) {
                warn.accept("config.json unreadable (" + e.getMessage() + "); using defaults and NOT overwriting the file");
                c = new ForensicsConfig();
                parsedOk = false;
            }
        }
        c.clamp();
        if (parsedOk) {
            try {
                Files.createDirectories(file.getParent());
                Files.writeString(file, c.toJson(), StandardCharsets.UTF_8);
            } catch (IOException e) {
                warn.accept("could not write config.json: " + e.getMessage());
            }
        }
        return c;
    }

    public void clamp() {
        maxIncidentFiles = Math.max(10, Math.min(5_000, maxIncidentFiles));
        maxTotalKb = Math.max(256, Math.min(1_048_576, maxTotalKb));
        actionLogMinutes = Math.max(0, Math.min(30, actionLogMinutes));
        trailChunkEntries = Math.max(1, Math.min(512, trailChunkEntries));
        trailPositionEntries = Math.max(1, Math.min(256, trailPositionEntries));
        positionSampleTicks = Math.max(20, Math.min(12_000, positionSampleTicks));
        cooldownSecondsPerPlayer = Math.max(0, Math.min(3_600, cooldownSecondsPerPlayer));
        maxIncidentsPerMinute = Math.max(1, Math.min(600, maxIncidentsPerMinute));
        censusRadiusChunks = Math.max(0, Math.min(6, censusRadiusChunks));
        censusRecentChunks = Math.max(0, Math.min(128, censusRecentChunks));
        censusMaxChunks = Math.max(1, Math.min(256, censusMaxChunks));
        networkErrorWindowMs = Math.max(0, Math.min(60_000, networkErrorWindowMs));
        controlSampleTicks = Math.max(1_200, Math.min(720_000, controlSampleTicks));
        maxControlLines = Math.max(20, Math.min(5_000, maxControlLines));
        suspectMinPlayers = Math.max(1, Math.min(20, suspectMinPlayers));
        suspectWindowDays = Math.max(1, Math.min(365, suspectWindowDays));
        modAlertMinCount = Math.max(2, Math.min(50, modAlertMinCount));
        spikeMinIncidents = Math.max(2, Math.min(500, spikeMinIncidents));
        spikeFactor = Math.max(2, Math.min(50, spikeFactor));
        playerFixMessageDays = Math.max(1, Math.min(60, playerFixMessageDays));
        lagMsptThreshold = Math.max(55, Math.min(10_000, lagMsptThreshold));
        healthTpsDropSeconds = Math.max(30, Math.min(600, healthTpsDropSeconds));
        healthCooldownMinutes = Math.max(5, Math.min(1440, healthCooldownMinutes));
        sparkProfileSeconds = Math.max(10, Math.min(300, sparkProfileSeconds));
        archiveMaxMb = Math.max(10, Math.min(100_000, archiveMaxMb));
        lagSeconds = Math.max(3, Math.min(600, lagSeconds));
        lagCooldownMinutes = Math.max(1, Math.min(1440, lagCooldownMinutes));
        discordMaxPerMinute = Math.max(1, Math.min(30, discordMaxPerMinute));
        panelPort = Math.max(1024, Math.min(65_535, panelPort));
        panelStaffFallbackLevel = Math.max(1, Math.min(4, panelStaffFallbackLevel));
        panelAdminFallbackLevel = Math.max(1, Math.min(4, panelAdminFallbackLevel));
        panelHelperFallbackLevel = Math.max(0, Math.min(4, panelHelperFallbackLevel));
        if (panelHelperPermission == null || panelHelperPermission.isBlank()) panelHelperPermission = "crashforensics.helper";
        if (panelAdminPermission == null || panelAdminPermission.isBlank())
            panelAdminPermission = "crashforensics.admin";
        if (panelTlsKeystore == null) panelTlsKeystore = "";
        if (panelTlsKeystorePassword == null) panelTlsKeystorePassword = "";
        panelLongLinkDays = Math.max(0, Math.min(3_650, panelLongLinkDays));
        incidentLogTailLines = Math.max(0, Math.min(500, incidentLogTailLines));
        incidentRetentionDays = Math.max(0, Math.min(3_650, incidentRetentionDays));
        statsHistoryHours = Math.max(0, Math.min(168, statsHistoryHours));
        if (panelPublicUrl == null) panelPublicUrl = "";
        if (panelStaffPermission == null || panelStaffPermission.isBlank())
            panelStaffPermission = "crashforensics.staff";
        if (panelBind == null || panelBind.isBlank()) panelBind = "0.0.0.0";
        modSource = modSource == null ? "both" : modSource.strip().toLowerCase(Locale.ROOT);
        if (!CHOICES.get("modSource").contains(modSource)) modSource = "both";
        clientPack = clientPack == null ? "" : clientPack.strip();
        if (clientPack.length() > 300) clientPack = clientPack.substring(0, 300);
        if (panelAllowedHosts == null) panelAllowedHosts = new ArrayList<>();
        if (ignoredReasons == null) ignoredReasons = new ArrayList<>(DEFAULT_IGNORED);
    }

    public String toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("enabled", enabled);
        o.addProperty("maxIncidentFiles", maxIncidentFiles);
        o.addProperty("maxTotalKb", maxTotalKb);
        o.addProperty("actionLogMinutes", actionLogMinutes);
        o.addProperty("trailChunkEntries", trailChunkEntries);
        o.addProperty("trailPositionEntries", trailPositionEntries);
        o.addProperty("positionSampleTicks", positionSampleTicks);
        o.addProperty("cooldownSecondsPerPlayer", cooldownSecondsPerPlayer);
        o.addProperty("maxIncidentsPerMinute", maxIncidentsPerMinute);
        o.addProperty("censusRadiusChunks", censusRadiusChunks);
        o.addProperty("censusRecentChunks", censusRecentChunks);
        o.addProperty("censusMaxChunks", censusMaxChunks);
        o.addProperty("networkErrorWindowMs", networkErrorWindowMs);
        o.addProperty("controlSampleTicks", controlSampleTicks);
        o.addProperty("maxControlLines", maxControlLines);
        o.addProperty("suspectMinPlayers", suspectMinPlayers);
        o.addProperty("suspectWindowDays", suspectWindowDays);
        o.addProperty("modAlertMinCount", modAlertMinCount);
        o.addProperty("spikeMinIncidents", spikeMinIncidents);
        o.addProperty("spikeFactor", spikeFactor);
        o.addProperty("playerFixMessages", playerFixMessages);
        o.addProperty("modChangelogs", modChangelogs);
        o.addProperty("modUpdateCheck", modUpdateCheck);
        o.addProperty("modSource", modSource);
        o.addProperty("clientPack", clientPack);
        o.addProperty("serverCrashIncidents", serverCrashIncidents);
        o.addProperty("lagCapture", lagCapture);
        o.addProperty("healthWatch", healthWatch);
        o.addProperty("runtimeWatch", runtimeWatch);
        o.addProperty("logWatch", logWatch);
        o.addProperty("logWatchDiscord", logWatchDiscord);
        o.addProperty("sparkAutoProfile", sparkAutoProfile);
        o.addProperty("sparkProfileSeconds", sparkProfileSeconds);
        o.addProperty("healthTpsDropSeconds", healthTpsDropSeconds);
        o.addProperty("healthCooldownMinutes", healthCooldownMinutes);
        o.addProperty("archiveEnabled", archiveEnabled);
        o.addProperty("archiveMaxMb", archiveMaxMb);
        o.addProperty("lagMsptThreshold", lagMsptThreshold);
        o.addProperty("lagSeconds", lagSeconds);
        o.addProperty("lagCooldownMinutes", lagCooldownMinutes);
        o.addProperty("serverUncleanStopIncidents", serverUncleanStopIncidents);
        o.addProperty("playerFixMessageDays", playerFixMessageDays);
        o.addProperty("knownIssuesOnJoin", knownIssuesOnJoin);
        o.addProperty("discordMaxPerMinute", discordMaxPerMinute);
        o.addProperty("incidentLogTailLines", incidentLogTailLines);
        o.addProperty("incidentRetentionDays", incidentRetentionDays);
        o.addProperty("statsHistoryHours", statsHistoryHours);
        o.addProperty("panelEnabled", panelEnabled);
        o.addProperty("panelBind", panelBind);
        o.addProperty("panelPort", panelPort);
        o.addProperty("clientUploadEnabled", clientUploadEnabled);
        o.addProperty("clientUploadMaxPerHour", clientUploadMaxPerHour);
        o.addProperty("clientUploadMaxKb", clientUploadMaxKb);
        o.addProperty("panelSharedTokenActions", panelSharedTokenActions);
        o.addProperty("panelTlsKeystore", panelTlsKeystore);
        o.addProperty("panelTlsKeystorePassword", panelTlsKeystorePassword);
        JsonArray phosts = new JsonArray();
        for (String h : panelAllowedHosts) phosts.add(h);
        o.add("panelAllowedHosts", phosts);
        o.addProperty("panelActionsEnabled", panelActionsEnabled);
        o.addProperty("panelPublicUrl", panelPublicUrl);
        o.addProperty("panelStaffPermission", panelStaffPermission);
        o.addProperty("panelStaffFallbackLevel", panelStaffFallbackLevel);
        o.addProperty("panelAdminPermission", panelAdminPermission);
        o.addProperty("panelHelperPermission", panelHelperPermission);
        o.addProperty("panelHelperFallbackLevel", panelHelperFallbackLevel);
        o.addProperty("panelAdminFallbackLevel", panelAdminFallbackLevel);
        o.addProperty("panelLongLinkDays", panelLongLinkDays);
        o.addProperty("panelTeleportSafe", panelTeleportSafe);
        JsonArray a = new JsonArray();
        for (String s : ignoredReasons) a.add(s);
        o.add("ignoredReasons", a);
        return new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(group(o)) + "\n";
    }

    private static boolean bool(JsonObject o, String k, boolean d) {
        JsonElement e = o.get(k);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isBoolean() ? e.getAsBoolean() : d;
    }

    private static String str(JsonObject o, String k, String d) {
        JsonElement e = o.get(k);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isString() ? e.getAsString() : d;
    }

    private static int num(JsonObject o, String k, int d) {
        JsonElement e = o.get(k);
        return e != null && e.isJsonPrimitive() && e.getAsJsonPrimitive().isNumber() ? e.getAsInt() : d;
    }
}
