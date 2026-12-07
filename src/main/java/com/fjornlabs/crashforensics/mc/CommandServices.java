package com.fjornlabs.crashforensics.mc;

import com.fjornlabs.crashforensics.CrashForensics;
import com.fjornlabs.crashforensics.command.ForensicsServices;
import com.fjornlabs.crashforensics.core.*;
import com.fjornlabs.crashforensics.incident.*;
import com.fjornlabs.crashforensics.panel.LinkStore;
import com.fjornlabs.crashforensics.panel.PanelHost;
import com.fjornlabs.crashforensics.panel.PanelServer;
import com.google.gson.*;
import net.minecraft.server.level.ServerPlayer;
import java.util.*;
import java.util.concurrent.*;

/**
 * What the command classes may see of this mod.
 */
final class CommandServices implements ForensicsServices {
    private final ForensicsEvents ev;

    CommandServices(ForensicsEvents ev) {
        this.ev = ev;
    }

    @Override
    public void lastCrash(ServerPlayer player) {
        ev.lastCrash(player);
    }

    @Override
    public String bugReport(ServerPlayer p, String text) {
        return ev.recordReport(p.getGameProfile().getName(), p.getUUID().toString(), text);
    }

    @Override
    public ForensicsConfig config() {
        return ev.cfg;
    }

    @Override
    public boolean active() {
        return ev.feed != null;
    }

    @Override
    public String statusLine() {
        DisconnectFeed f = ev.feed;
        return f == null ? "not active" : f.statsLine();
    }

    @Override
    public IncidentService incidents() {
        return ev.incidentService;
    }

    @Override
    public DiscordService discord() {
        return ev.discord;
    }

    @Override
    public List<String> reloadAll() {
        return ev.reloadAll();
    }

    @Override
    public LinkStore links() {
        return ev.links;
    }

    @Override
    public boolean panelTls() {
        PanelServer ps = ev.panel;
        return ps != null && ps.tls();
    }

    @Override
    public int panelPort() {
        PanelServer ps = ev.panel;
        return ps == null ? -1 : ps.port();
    }

    @Override
    public boolean isStaff(ServerPlayer p) {
        StaffCheck sc = ev.staffCheck;
        return sc != null && sc.isStaff(p);
    }

    @Override
    public String maintenance(int minutes, String by) {
        return ev.setMaintenance(minutes, by);
    }

    @Override
    public boolean isHelper(ServerPlayer p) {
        StaffCheck sc = ev.staffCheck;
        return sc != null && sc.isHelper(p);
    }

    @Override
    public boolean isAdmin(ServerPlayer p) {
        StaffCheck sc = ev.staffCheck;
        return sc != null && sc.isAdmin(p);
    }

    @Override
    public void async(Runnable work) {
        IncidentWriter w = ev.writer;
        if (w != null) w.execute(work);
        else {
            Thread t = new Thread(work, "CrashForensics-Command");
            t.setDaemon(true);
            t.start();
        }
    }

    @Override
    public List<IncidentView> incidentViews() {
        return ev.incidentViews;
    }

    @Override
    public String incidentLink(String id) {
        return ev.incidentLink(id);
    }

    @Override
    public JsonElement suspects() {
        return new DiscordHost(ev).suspects();
    }

    @Override
    public JsonObject liveStatus() {
        JsonObject o = new DiscordHost(ev).liveStatus();
        if (o == null) return null;
        PanelHost.Live lv = ev.liveState;
        if (lv.memMaxMb() > 0) {
            o.addProperty("memUsedMb", lv.memUsedMb());
            o.addProperty("memMaxMb", lv.memMaxMb());
        }
        return o;
    }
}
