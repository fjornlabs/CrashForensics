package com.fjornlabs.crashforensics.panel;

import com.fjornlabs.crashforensics.core.IncidentView;

import java.util.List;
import java.util.UUID;

/**
 * What the panel may ask of the mod. Implementations MUST be thread-safe and must never touch world or game
 * state: everything returned is an immutable snapshot, and requests only enqueue work for the server thread.
 */
public interface PanelHost {
    /** staff = may use the panel's actions (checked on the server thread when the snapshot is made). */
    record Who(UUID id, String name, boolean staff) {}

    /** Live snapshot, published by the server thread. */
    record Live(long timeMs, double msptAvg, List<Who> players) {}

    Live live();
    String statusLine();
    String suspectsJson();                // suspects.json text, or "" if none yet
    List<IncidentView> incidents();       // newest last
    boolean actionsEnabled();
    /** The panel has validated dim and numbers. The command will run AS this player, with this player's own permissions. */
    String requestTeleport(UUID player, String dim, int x, int z);
    /** Hide a suspect ("suspect" or "repeat") until more players/incidents are involved. Throws a Refused-like exception on bad input. */
    default void dismissSuspect(String kind, String dim, int cx, int cz, String by) {}
    default void restoreSuspect(String kind, String dim, int cx, int cz) {}
    /** A client upload was stored (called on an HTTP thread). Implementations only enqueue work. */
    default void clientUploadAccepted(String incidentId) {}
    /** Staff attached, removed or re-analyzed a log (mod alerts depend on analysis results). Only enqueues work. */
    default void analysisChanged() {}
    /** Something about this incident changed from the panel (status, logs, fixes...): the Discord post may need an edit. */
    default void incidentChanged(String id) {}
    default void incidentDeleted(String id) {}
    /** One sample per minute, oldest first (see core.ServerStats). */
    default List<com.fjornlabs.crashforensics.core.ServerStats.Sample> statsSamples() { return List.of(); }
    /** The Mods tab: server mods, mod-rule hits, which players sent their mod lists. */
    default com.google.gson.JsonObject modsJson() { return new com.google.gson.JsonObject(); }
    default com.google.gson.JsonArray dismissedSuspects() { return new com.google.gson.JsonArray(); }
}
