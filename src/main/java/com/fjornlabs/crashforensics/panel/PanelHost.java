package com.fjornlabs.crashforensics.panel;

import com.fjornlabs.crashforensics.core.IncidentView;
import com.fjornlabs.crashforensics.core.ServerStats;
import com.fjornlabs.crashforensics.incident.Refused;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.util.List;
import java.util.UUID;

/**
 * What the panel may ask of the mod. Implementations MUST be thread-safe and must never touch world or game
 * state: everything returned is an immutable snapshot, and requests only enqueue work for the server thread.
 */
public interface PanelHost {
    /**
     * staff = may use the panel's actions (checked on the server thread when the snapshot is made).
     */
    record Who(UUID id, String name, boolean staff) {
    }

    /**
     * Live snapshot, published by the server thread.
     */
    record Live(long timeMs, double msptAvg, List<Who> players, int memUsedMb, int memMaxMb, long startedMs) {
        public Live(long timeMs, double msptAvg, List<Who> players) {
            this(timeMs, msptAvg, players, 0, 0, 0);
        }
    }

    Live live();

    String statusLine();

    String suspectsJson();                // suspects.json text, or "" if none yet

    List<IncidentView> incidents();       // newest last

    boolean actionsEnabled();

    /**
     * The panel has validated dim and numbers. The command will run AS this player, with this player's own permissions.
     */
    String requestTeleport(UUID player, String dim, int x, int z);

    /**
     * Hide a suspect ("suspect" or "repeat") until more players/incidents are involved. Throws a Refused-like exception on bad input.
     */
    default void dismissSuspect(String kind, String dim, int cx, int cz, String by) {
    }

    /**
     * delete = hide for good (until restored), instead of until it gets worse.
     */
    default void dismissSuspect(String kind, String dim, int cx, int cz, String by, boolean delete) {
        dismissSuspect(kind, dim, cx, cz, by);
    }

    default void restoreSuspect(String kind, String dim, int cx, int cz) {
    }

    /**
     * A client upload was stored (called on an HTTP thread). Implementations only enqueue work.
     */
    default void clientUploadAccepted(String incidentId) {
    }

    /**
     * Staff attached, removed or re-analyzed a log (mod alerts depend on analysis results). Only enqueues work.
     */
    default void analysisChanged() {
    }

    /**
     * Something about this incident changed from the panel (status, logs, fixes...): the Discord post may need an edit.
     */
    default void incidentChanged(String id) {
    }

    default void incidentDeleted(String id) {
    }

    /**
     * One sample per minute, oldest first (see core.ServerStats).
     */
    default List<ServerStats.Sample> statsSamples() {
        return List.of();
    }

    /**
     * The Mods tab: server mods, mod-rule hits, which players sent their mod lists.
     */
    default JsonObject modsJson() {
        return new JsonObject();
    }

    default JsonArray dismissedSuspects() {
        return new JsonArray();
    }

    /**
     * The newest server mod change with incident rates before/after (see ModHistory), or null.
     */
    default JsonObject lastModChange() {
        return null;
    }

    /**
     * Disk space and start times, for the Overview.
     */
    default JsonObject serverInfo() {
        return null;
    }

    /**
     * The ignored disconnect messages (config.json): patterns with hits since the start, the last ignored, the defaults.
     */
    default JsonObject ignoredReasons() {
        return new JsonObject();
    }
    /** action: add | remove | reset (back to the defaults). Saved into config.json and used at once. Returns the new state. */
    /**
     * Settings tab: config.json as sections and fields, and discord.json without the token.
     */
    default JsonObject settings() {
        return new JsonObject();
    }

    /**
     * Saves config.json edits ({field: value}) and applies them as /forensics reload does. Returns {lines, settings}.
     */
    default JsonObject saveSettings(JsonObject edits, String by) {
        throw new Refused("Not available.");
    }

    /**
     * Saves discord.json edits and applies them.
     */
    default JsonObject saveDiscordSettings(JsonObject edits, String by) {
        throw new Refused("Not available.");
    }

    /**
     * Checks the token and channels and posts a test message to each (blocks up to ~15 s).
     */
    default JsonObject discordTest() {
        throw new Refused("Not available.");
    }

    /**
     * A personal link holder's in-game role now: "admin", "staff" or "none" (no longer staff: the link stops working).
     */
    default String linkRole(UUID id) {
        return "staff";
    }

    /**
     * Admins: every personal link with its owner's role, and how access is decided.
     */
    default JsonObject access() {
        return new JsonObject();
    }

    /**
     * Sets a player's role in LuckPerms (admin, staff, helper, none, auto). who: their UUID, or a name the server has
     * seen. Returns a message; Refused without LuckPerms or for one's own role.
     */
    default String setRole(String who, String role, UUID byId, String by) {
        throw new Refused("Not available.");
    }

    default void revokeLink(UUID id, String by) {
        throw new Refused("Not available.");
    }

    /**
     * Deletes one mod ("mods") or config ("configs") change from its history for good.
     */
    default void deleteChange(String kind, long atMs, String by) {
        throw new Refused("Not available.");
    }

    /**
     * Posts the summary of the last 1 or 7 days to Discord now. Returns a message.
     */
    default String sendDigest(int days, String by) {
        throw new Refused("Not available.");
    }
    /**
     * A bug report from a player's game (the in-game window): recorded on the server thread like /bugreport (position and
     * surroundings if the player is online). Returns the incident's folder name. Throws Refused when the player sends too many.
     */
    /**
     * Saves (or with "" removes) the CurseForge API key; admins only.
     */
    default String setCurseForgeKey(String key, String by) {
        throw new Refused("Not available.");
    }

    /**
     * Starts comparing the server's mods with the client pack on CurseForge.
     */
    default String setPackSide(long projectId, String side, String by) {
        throw new Refused("Not available.");
    }

    /**
     * One player's page: online now (with their recent actions), their mod differences and their system. Their incidents
     * and bug reports come from the incident list the panel already has.
     */
    /**
     * Staff ask the incident's player for their log: sent to their game now, or when they next join. Returns a message.
     */
    default String askForLog(String id, String by) {
        throw new Refused("Not available.");
    }

    /**
     * A log the player's game sends for an ask: the incident it belongs to, or Refused when there is no such ask from this
     * player (each request code works once).
     */
    default String takeAskedLog(String request, String name) {
        throw new Refused("Not available.");
    }

    /** Maintenance mode: minutes > 0 starts it, 0 ends it. Returns a message. */
    default String maintenance(int minutes, String by) {
        throw new Refused("Not available.");
    }

    /** {active, untilMs?, by?} for the panel's top bar. */
    default JsonObject maintenanceJson() {
        return new JsonObject();
    }

    /**
     * For the Overview: causes that are probably fixed (with their open incidents) and the top causes per week.
     */
    default JsonObject insights() {
        return new JsonObject();
    }

    /**
     * Deletes everything recorded about one player: their incidents and bug reports (logs, pictures, notes), their mod
     * list and open log requests. Returns a message.
     */
    default String deletePlayer(String name, String by) {
        throw new Refused("Not available.");
    }

    default JsonObject player(String name) {
        throw new Refused("Not available.");
    }

    default String compareClientPack(String by) {
        throw new Refused("Not available.");
    }

    /**
     * Hides a found connection (by its id) for good.
     */
    default void dismissConnection(String id, String by) {
        throw new Refused("Not available.");
    }

    /**
     * The server log watch: {enabled, problems:[...], dropped}.
     */
    default JsonObject logWatch() {
        return new JsonObject();
    }

    /**
     * mute, unmute or delete one log watch problem (by its key).
     */
    default void logWatchChange(String key, String action, String by) {
        throw new Refused("Not available.");
    }

    /**
     * Starts a spark profile ("profile") or heap summary ("heap"); the link shows up in serverInfo().spark.runs.
     */
    default String sparkRun(String what, String by) {
        throw new Refused("Not available.");
    }

    /**
     * Posts or updates the Discord message with the bug report button; returns what happened.
     */
    default String postReportButton(String by) {
        throw new Refused("Not available.");
    }

    default String playerReport(String name, String uuid, String text) {
        throw new Refused("Not available.");
    }

    /**
     * Would this disconnect message be ignored? {ignored, pattern?, kind}.
     */
    default JsonObject testIgnored(String text) {
        return new JsonObject();
    }

    default JsonObject changeIgnoredReasons(String action, String pattern, String by) {
        throw new Refused("Not available.");
    }

    /**
     * The summary of the last `days` days (1 or 7).
     */
    default JsonObject digest(int days) {
        return new JsonObject();
    }

    /**
     * The mod rules (mod-rules.json) for the Rules tab; save/delete throw a Refused-like exception on bad input.
     */
    default JsonObject modRules() {
        return new JsonObject();
    }

    default String saveModRule(JsonObject rule) {
        throw new IllegalStateException("mod rules are not available");
    }

    default void deleteModRule(String id) {
        throw new IllegalStateException("mod rules are not available");
    }
}
