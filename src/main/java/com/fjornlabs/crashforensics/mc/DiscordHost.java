package com.fjornlabs.crashforensics.mc;

import com.fjornlabs.crashforensics.core.*;
import com.fjornlabs.crashforensics.incident.*;
import com.fjornlabs.crashforensics.panel.PanelHost;
import com.google.gson.*;
import net.neoforged.fml.loading.FMLPaths;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;

/**
 * What the Discord service may ask of the mod. Thread-safe: only published snapshots.
 */
final class DiscordHost implements DiscordService.Host {
    private final ForensicsEvents ev;

    DiscordHost(ForensicsEvents ev) {
        this.ev = ev;
    }

    @Override
    public List<IncidentView> views() {
        return ev.incidentViews;
    }

    @Override
    public JsonElement suspects() {
        String sj = ev.suspectsJson;
        try {
            return sj == null || sj.isBlank() ? null : JsonParser.parseString(sj);
        } catch (RuntimeException e) {
            return null;
        }
    }

    @Override
    public String incidentLink(String id) {
        return ev.incidentLink(id);
    }

    @Override
    public String panelLink() {
        return ev.cfg.panelEnabled && !ev.cfg.panelPublicUrl.isBlank() ? ev.cfg.panelPublicUrl.replaceAll("/+$", "") + "/" : null;
    }

    @Override
    public JsonObject digest(int days) {
        return ev.digestJson(days);
    }

    @Override
    public Path gameDir() {
        return FMLPaths.GAMEDIR.get();
    }

    @Override
    public void analysisChanged() {
        ev.writer.execute(ev::refreshSuspects);
    }

    @Override
    public String playerReport(String name, String uuid, String text) {
        return ev.reportFromOtherThread(name, uuid, text);
    }

    @Override
    public JsonObject liveStatus() {
        PanelHost.Live lv = ev.liveState;
        if (lv == null || lv.timeMs() == 0) return null;
        JsonObject o = new JsonObject();
        double tps = ServerStats.tpsFromMspt(lv.msptAvg());
        o.addProperty("tpsValue", tps);
        o.addProperty("tps", String.format(Locale.ROOT, "%.1f (%.0f ms per tick)", tps, lv.msptAvg()));
        o.addProperty("players", lv.players().size());
        long up = System.currentTimeMillis() - ev.runStartMs;
        o.addProperty("upFor", up < 3_600_000L ? (up / 60_000) + " min" : up < 172_800_000L ? (up / 3_600_000L) + " h " + (up / 60_000 % 60) + " min" : (up / 86_400_000L) + " days");
        IncidentView lastServer = null;
        for (IncidentView v : ev.incidentViews)
            if ("server".equals(v.category()) && (lastServer == null || v.timeMs() > lastServer.timeMs()))
                lastServer = v;
        if (lastServer != null) {
            long ago = System.currentTimeMillis() - lastServer.timeMs();
            o.addProperty("lastServerCrash", ago < 3_600_000L ? (ago / 60_000) + " min ago" : ago < 172_800_000L ? (ago / 3_600_000L) + " h ago" : (ago / 86_400_000L) + " days ago");
        } else o.addProperty("lastServerCrash", "none recorded");
        return o;
    }

    @Override
    public String healthLine() {
        var st = ev.stats;
        if (st == null) return null;
        long now = System.currentTimeMillis();
        int inc24 = 0;
        for (IncidentView v : ev.incidentViews)
            if (now - v.timeMs() <= 86_400_000L && !"report".equals(v.category())) inc24++;
        var h = HealthGrade.compute(st.snapshot(), now, inc24, 0, 0);
        return "Grade " + h.grade() + " (" + h.score() + "/100): " + h.label();
    }

    @Override
    public String askForLog(String id, String by) {
        return ev.askForLog(id, by);
    }
}
