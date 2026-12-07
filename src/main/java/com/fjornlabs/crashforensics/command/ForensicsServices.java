package com.fjornlabs.crashforensics.command;

import com.fjornlabs.crashforensics.core.ForensicsConfig;
import com.fjornlabs.crashforensics.core.IncidentView;
import com.fjornlabs.crashforensics.incident.DiscordService;
import com.fjornlabs.crashforensics.incident.IncidentService;
import com.fjornlabs.crashforensics.panel.LinkStore;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.minecraft.server.level.ServerPlayer;

import java.util.List;

/**
 * The narrow view of the mod that commands may use. Implemented by the event class; keeps commands free of mod internals.
 */
public interface ForensicsServices {
    ForensicsConfig config();

    boolean active();

    String statusLine();

    /**
     * The incident folders, notes, logs and analysis.
     */
    IncidentService incidents();

    /**
     * May be null (Discord off).
     */
    DiscordService discord();

    /**
     * /forensics reload: re-reads every config file and applies what it can. One line per file or note. Server thread.
     */
    List<String> reloadAll();

    /**
     * May be null (panel off).
     */
    LinkStore links();

    /**
     * True if the panel serves HTTPS.
     */
    boolean panelTls();

    /**
     * -1 if the panel is not running.
     */
    int panelPort();

    /**
     * Staff (LuckPerms crashforensics.staff, or operator fallback): every /forensics command. Admins count as staff.
     */
    boolean isStaff(ServerPlayer player);

    /**
     * Maintenance mode: minutes > 0 starts or extends it, 0 ends it, -1 only says how it is. Returns a message.
     */
    String maintenance(int minutes, String by);

    /** Helper or higher: may use /forensics panel (and see /forensics). */
    boolean isHelper(ServerPlayer player);

    /**
     * /lastcrash: looks up this player's newest crash off the server thread and messages them.
     */
    void lastCrash(ServerPlayer player);

    /**
     * Admin (crashforensics.admin or higher operator): also other people's panel access.
     */
    boolean isAdmin(ServerPlayer player);

    /**
     * /bugreport: records a player's bug report (server thread). Returns the incident's folder name; Refused when too many.
     */
    String bugReport(ServerPlayer player, String text);

    /**
     * Runs file work off the server thread (the incident writer thread).
     */
    void async(Runnable work);

    /**
     * The current incident list (immutable snapshot).
     */
    List<IncidentView> incidentViews();

    /**
     * Panel link to an incident, or null when no panel address is set.
     */
    String incidentLink(String id);

    /**
     * The alerts report (suspects JSON) for severities and counts, or null.
     */
    JsonElement suspects();

    /**
     * TPS, players, memory, uptime and the last server crash, for /forensics status. Null before the first second.
     */
    JsonObject liveStatus();
}
