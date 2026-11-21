package com.fjornlabs.crashforensics.command;

import com.fjornlabs.crashforensics.incident.DiscordService;
import com.fjornlabs.crashforensics.incident.IncidentService;
import com.fjornlabs.crashforensics.core.ForensicsConfig;
import com.fjornlabs.crashforensics.panel.LinkStore;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;

/** The narrow view of the mod that commands may use. Implemented by the event class; keeps commands free of mod internals. */
public interface ForensicsServices {
    ForensicsConfig config();
    boolean active();
    String statusLine();
    String suspectsText();
    /** The incident folders, notes, logs and analysis. */
    IncidentService incidents();
    /** May be null (Discord off). */
    DiscordService discord();
    /** /forensics reload: re-reads every config file and applies what it can. One line per file or note. Server thread. */
    java.util.List<String> reloadAll();
    /** Re-reads crash-forensics/discord.json and applies it. Returns the new status line. */
    String reloadDiscord();
    /** May be null (panel off). */
    LinkStore links();
    /** True if the panel serves HTTPS. */
    boolean panelTls();
    /** -1 if the panel is not running. */
    int panelPort();
    /** Staff (LuckPerms crashforensics.staff, or operator fallback): every /forensics command. Admins count as staff. */
    boolean isStaff(ServerPlayer player);
    /** /lastcrash: looks up this player's newest crash off the server thread and messages them. */
    void lastCrash(ServerPlayer player);
    /** Admin (crashforensics.admin or higher operator): also other people's panel access. */
    boolean isAdmin(ServerPlayer player);
}
