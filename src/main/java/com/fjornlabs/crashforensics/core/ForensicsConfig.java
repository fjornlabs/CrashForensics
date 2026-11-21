package com.fjornlabs.crashforensics.core;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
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
     * {flat name used in the code, section, short key in the file}. Old flat files (and old key names) still load.
     */
    private static final String[][] LAYOUT = {
            {"enabled", "general", "enabled"}, {"statsHistoryHours", "general", "statsHistoryHours"}, {"incidentLogTailLines", "general", "serverLogLines"}, {"incidentRetentionDays", "general", "keepDays"},
            {"panelEnabled", "panel", "enabled"}, {"panelPort", "panel", "port"}, {"panelPublicUrl", "panel", "publicUrl"}, {"panelBind", "panel", "bind"}, {"panelActionsEnabled", "panel", "actionsEnabled"},
            {"discordWebhookUrl", "discord", "webhookUrl"}, {"discordPostIncidents", "discord", "postIncidents"}, {"discordPostSuspects", "discord", "postSuspects"},
            {"clientUploadEnabled", "clientUploads", "enabled"}, {"clientUploadMaxPerHour", "clientUploads", "maxPerHour"}, {"clientUploadMaxKb", "clientUploads", "maxKb"},
            {"serverCrashIncidents", "serverCrashes", "enabled"}, {"serverUncleanStopIncidents", "serverCrashes", "uncleanStops"},
            {"playerFixMessages", "players", "fixMessages"}, {"playerFixMessageDays", "players", "fixMessageDays"},
            {"panelStaffPermission", "permissions", "staffPermission"}, {"panelStaffFallbackLevel", "permissions", "staffOpLevel"}, {"panelAdminPermission", "permissions", "adminPermission"}, {"panelAdminFallbackLevel", "permissions", "adminOpLevel"},
            {"suspectMinPlayers", "detection", "suspectMinPlayers"}, {"suspectWindowDays", "detection", "suspectWindowDays"}, {"modAlertMinCount", "detection", "modAlertMinCount"}, {"ignoredReasons", "detection", "ignoredReasons"},
            {"maxIncidentFiles", "limits", "maxIncidentFiles"}, {"maxTotalKb", "limits", "maxTotalKb"}, {"cooldownSecondsPerPlayer", "limits", "cooldownSecondsPerPlayer"}, {"maxIncidentsPerMinute", "limits", "maxIncidentsPerMinute"}, {"discordMaxPerMinute", "limits", "discordMaxPerMinute"},
            {"trailChunkEntries", "tuning", "trailChunkEntries"}, {"trailPositionEntries", "tuning", "trailPositionEntries"}, {"positionSampleTicks", "tuning", "positionSampleTicks"},
            {"censusRadiusChunks", "tuning", "censusRadiusChunks"}, {"censusRecentChunks", "tuning", "censusRecentChunks"}, {"censusMaxChunks", "tuning", "censusMaxChunks"},
            {"networkErrorWindowMs", "tuning", "networkErrorWindowMs"}, {"controlSampleTicks", "tuning", "controlSampleTicks"}, {"maxControlLines", "tuning", "maxControlLines"},
            {"panelTlsKeystore", "panelAdvanced", "tlsKeystore"}, {"panelTlsKeystorePassword", "panelAdvanced", "tlsKeystorePassword"}, {"panelAllowedHosts", "panelAdvanced", "allowedHosts"},
            {"panelSharedTokenActions", "panelAdvanced", "sharedTokenActions"}, {"panelLongLinkDays", "panelAdvanced", "longLinkDays"}, {"panelTeleportSafe", "panelAdvanced", "teleportSafe"},
    };

    private static final String[][] SECTION_ABOUT = {
            {"general", "Main switch, how many server log lines are attached to each incident (0 = none), how many days incidents are kept (0 = forever) and how many hours of TPS/memory history the Overview charts keep (0 = live only)."},
            {"panel", "The web panel. port = the port staff open (must be reachable), publicUrl = the address used in /forensics panel links and Discord posts, bind = which network interface to listen on, actionsEnabled = false makes the panel read-only."},
            {"discord", "Old webhook settings, kept only so old files still load. Discord now uses a bot: set it up in crash-forensics/discord.json. webhookUrl is ignored."},
            {"clientUploads", "Accept crash reports sent by the client companion mod (on by default; only the upload token opens it). maxPerHour is per remote address, maxKb is the biggest accepted upload."},
            {"serverCrashes", "At each start, turn new server crash reports (crash-reports/*-server.txt and *-fml.txt) into incidents, with the end of that run's server log attached. uncleanStops = also create one when the last run ended without a clean stop and without a crash report (killed, out of memory, host restart)."},
            {"players", "fixMessages = when a player joins after a crash that matches a fix staff recorded (and marked \"tell players\"), tell them that fix in chat, once per incident; fixMessageDays = only for crashes at most this many days old."},
            {"permissions", "Who counts as staff/admin: a LuckPerms permission node, or (without the node) an operator at least at the given op level."},
            {"detection", "suspectMinPlayers = how many different players must be affected before a chunk is flagged; suspectWindowDays = how far back incidents count; modAlertMinCount = in how many different incidents a mod must be blamed (or how many different affected players must share the same mod difference) before it becomes a mod alert; ignoredReasons = disconnect messages that are NOT incidents (regular expressions)."},
            {"limits", "Safety limits so the mod can never fill the disk or flood Discord. Rarely needs changing."},
            {"tuning", "How much detail is recorded about the world around a player. Defaults are fine; raise only if incidents lack context."},
            {"panelAdvanced", "HTTPS keystore, extra allowed Host names (behind a proxy), whether the shared token may add notes/logs, personal link lifetime in days, safe teleports."},
    };

    private static JsonObject flatten(JsonObject o) {
        JsonObject flat = new JsonObject();
        for (var e : o.entrySet()) flat.add(e.getKey(), e.getValue());
        for (String[] m : LAYOUT) {
            JsonElement sec = o.get(m[1]);
            if (sec != null && sec.isJsonObject() && sec.getAsJsonObject().has(m[2])) flat.add(m[0], sec.getAsJsonObject().get(m[2]));
        }
        return flat;
    }

    private static JsonObject group(JsonObject flat) {
        JsonObject out = new JsonObject();
        out.addProperty("_readme", "Crash Forensics settings. Everyday settings are at the top; 'limits', 'tuning' and 'panelAdvanced' rarely need changes. Keys starting with _ are notes and are ignored. Restart the server after editing.");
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
    public boolean playerFixMessages = true;
    public boolean serverCrashIncidents = true;
    public boolean serverUncleanStopIncidents = true;
    public int playerFixMessageDays = 7;
    public String discordWebhookUrl = "";          // SECRET. Empty = Discord alerts off.
    public int discordMaxPerMinute = 5;
    public boolean discordPostIncidents = true;
    public boolean discordPostSuspects = true;
    public int incidentLogTailLines = 50;           // last N lines of the server log are attached to each new incident and analyzed; 0 = off
    public int statsHistoryHours = 24;              // TPS / memory / player samples (one per minute) kept for the Overview charts; 0 = in memory only
    public int incidentRetentionDays = 60;          // incident folders older than this are deleted (folders with staff notes are kept); 0 = never
    public boolean panelEnabled = true;
    public String panelBind = "0.0.0.0";            // all interfaces, so port forwarding works. "127.0.0.1" = this machine only
    public int panelPort = 8765;
    public boolean clientUploadEnabled = true;      // accept crash data from the companion mod at POST /api/client-upload (needs the panel; token in upload-token.txt)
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
    public int panelAdminFallbackLevel = 3;         // operators at this level count as admin without the node
    public boolean panelTeleportSafe = true;        // true: land on solid ground (spreadplayers). false: plain tp at the same height
    public int panelLongLinkDays = 90;              // personal links (/forensics panel); 0 = never expire
    public List<String> ignoredReasons = new ArrayList<>(DEFAULT_IGNORED);

    /** Reads every known key (sectioned or old flat names) of one parsed config.json into c. */
    private static void read(ForensicsConfig c, JsonObject root) {
        JsonObject o = flatten(root);
        c.enabled = bool(o, "enabled", c.enabled);
        c.maxIncidentFiles = num(o, "maxIncidentFiles", c.maxIncidentFiles);
        c.maxTotalKb = num(o, "maxTotalKb", c.maxTotalKb);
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
        c.playerFixMessages = bool(o, "playerFixMessages", c.playerFixMessages);
        c.serverCrashIncidents = bool(o, "serverCrashIncidents", c.serverCrashIncidents);
        c.serverUncleanStopIncidents = bool(o, "serverUncleanStopIncidents", c.serverUncleanStopIncidents);
        c.playerFixMessageDays = num(o, "playerFixMessageDays", c.playerFixMessageDays);
        c.discordWebhookUrl = str(o, "discordWebhookUrl", c.discordWebhookUrl);
        c.discordMaxPerMinute = num(o, "discordMaxPerMinute", c.discordMaxPerMinute);
        c.discordPostIncidents = bool(o, "discordPostIncidents", c.discordPostIncidents);
        c.discordPostSuspects = bool(o, "discordPostSuspects", c.discordPostSuspects);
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
        if (b == null) b = o.get("benignReasonPatterns"); // old name used by the first M1 build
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
            if (!Files.isRegularFile(file)) { warn.accept("config.json not found"); return null; }
            ForensicsConfig c = new ForensicsConfig();
            read(c, JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject());
            c.clamp();
            return c;
        } catch (IOException | RuntimeException e) {
            warn.accept("config.json has an error (" + e.getMessage() + "); nothing was changed");
            return null;
        }
    }

    /** Copies every setting of other into this object, so everything holding this config sees the new values. */
    public void copyFrom(ForensicsConfig other) {
        try {
            for (java.lang.reflect.Field f : ForensicsConfig.class.getFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                Object v = f.get(other);
                f.set(this, v instanceof List<?> l ? new ArrayList<>(l) : v);
            }
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The name a setting has in config.json, e.g. "panel.port" for panelPort. */
    public static String fileName(String field) {
        for (String[] m : LAYOUT) if (m[0].equals(field)) return m[1] + "." + m[2];
        return field;
    }

    /** Names of the settings that differ from other (field names, as in the code). */
    public List<String> differences(ForensicsConfig other) {
        List<String> out = new ArrayList<>();
        try {
            for (java.lang.reflect.Field f : ForensicsConfig.class.getFields()) {
                if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                if (!java.util.Objects.equals(f.get(this), f.get(other))) out.add(f.getName());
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
        playerFixMessageDays = Math.max(1, Math.min(60, playerFixMessageDays));
        discordMaxPerMinute = Math.max(1, Math.min(30, discordMaxPerMinute));
        panelPort = Math.max(1024, Math.min(65_535, panelPort));
        panelStaffFallbackLevel = Math.max(1, Math.min(4, panelStaffFallbackLevel));
        panelAdminFallbackLevel = Math.max(1, Math.min(4, panelAdminFallbackLevel));
        if (panelAdminPermission == null || panelAdminPermission.isBlank()) panelAdminPermission = "crashforensics.admin";
        if (panelTlsKeystore == null) panelTlsKeystore = "";
        if (panelTlsKeystorePassword == null) panelTlsKeystorePassword = "";
        panelLongLinkDays = Math.max(0, Math.min(3_650, panelLongLinkDays));
        incidentLogTailLines = Math.max(0, Math.min(500, incidentLogTailLines));
        incidentRetentionDays = Math.max(0, Math.min(3_650, incidentRetentionDays));
        statsHistoryHours = Math.max(0, Math.min(168, statsHistoryHours));
        if (panelPublicUrl == null) panelPublicUrl = "";
        if (panelStaffPermission == null || panelStaffPermission.isBlank()) panelStaffPermission = "crashforensics.staff";
        if (panelBind == null || panelBind.isBlank()) panelBind = "0.0.0.0";
        if (panelAllowedHosts == null) panelAllowedHosts = new ArrayList<>();
        if (discordWebhookUrl == null) discordWebhookUrl = "";
        if (ignoredReasons == null) ignoredReasons = new ArrayList<>(DEFAULT_IGNORED);
    }

    public String toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("enabled", enabled);
        o.addProperty("maxIncidentFiles", maxIncidentFiles);
        o.addProperty("maxTotalKb", maxTotalKb);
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
        o.addProperty("playerFixMessages", playerFixMessages);
        o.addProperty("serverCrashIncidents", serverCrashIncidents);
        o.addProperty("serverUncleanStopIncidents", serverUncleanStopIncidents);
        o.addProperty("playerFixMessageDays", playerFixMessageDays);
        o.addProperty("discordWebhookUrl", discordWebhookUrl);
        o.addProperty("discordMaxPerMinute", discordMaxPerMinute);
        o.addProperty("discordPostIncidents", discordPostIncidents);
        o.addProperty("discordPostSuspects", discordPostSuspects);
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
