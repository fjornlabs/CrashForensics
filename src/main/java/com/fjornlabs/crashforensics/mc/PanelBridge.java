package com.fjornlabs.crashforensics.mc;

import com.fjornlabs.crashforensics.CrashForensics;
import com.fjornlabs.crashforensics.core.*;
import com.fjornlabs.crashforensics.incident.*;
import com.fjornlabs.crashforensics.panel.LinkStore;
import com.fjornlabs.crashforensics.panel.PanelHost;
import com.google.gson.*;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;

/**
 * What the HTTP threads see. Only snapshots and queues; no game state.
 */
final class PanelBridge implements PanelHost {
    private final ForensicsEvents ev;

    PanelBridge(ForensicsEvents ev) {
        this.ev = ev;
    }

    @Override
    public Live live() {
        return ev.liveState;
    }

    @Override
    public String statusLine() {
        DisconnectFeed f = ev.feed;
        return f == null ? "not active" : f.statsLine();
    }

    @Override
    public void incidentChanged(String id) {
        DiscordService d = ev.discord;
        if (d != null) d.touch(id);
    }

    @Override
    public void incidentDeleted(String id) {
        DiscordService d = ev.discord;
        if (d != null) d.deleted(id);
    }

    @Override
    public String suspectsJson() {
        return ev.suspectsJson;
    }

    @Override
    public List<IncidentView> incidents() {
        return ev.incidentViews;
    }

    @Override
    public List<ServerStats.Sample> statsSamples() {
        var s = ev.stats;
        return s == null ? List.of() : s.snapshot();
    }

    @Override
    public JsonObject modsJson() {
        var m = ev.modInventory;
        JsonObject o = m == null ? new JsonObject() : m.snapshot();
        var h = ev.modHistory;
        if (h != null) o.add("history", h.json(ev.incidentViews, System.currentTimeMillis()));
        var ch = ev.configHistory;
        if (ch != null) o.add("configHistory", ch.json(ev.incidentViews, System.currentTimeMillis()));
        var mu = ev.modUpdates;
        if (mu != null) {
            JsonObject u = mu.json();
            u.addProperty("enabled", ev.cfg.modUpdateCheck);
            u.addProperty("sourceSetting", ev.cfg.modSource);
            var cfo = ev.curseForge;
            u.addProperty("curseforgeKeySet", cfo != null && cfo.hasKey());
            // how often each mod is blamed in crashes of the last 30 days, and which are mod alerts: those updates matter most
            long from = System.currentTimeMillis() - 30L * 86_400_000L;
            List<IncidentView> recent = ev.incidentViews.stream().filter(v -> v.timeMs() >= from && !"report".equals(v.category())).toList();
            JsonObject blamed = new JsonObject();
            try {
                for (var e : ev.incidentService.causesFor(recent).values())
                    for (String k : e.keySet())
                        if (k.startsWith("mod:")) {
                            String mod = k.substring(4);
                            blamed.addProperty(mod, (blamed.has(mod) ? blamed.get(mod).getAsInt() : 0) + 1);
                        }
            } catch (RuntimeException ignored) {
            }
            u.add("blamed", blamed);
            JsonArray alerts = new JsonArray();
            try {
                var sj = ev.suspectsJson;
                if (sj != null && !sj.isBlank() && JsonParser.parseString(sj).getAsJsonObject().get("modSuspects") instanceof JsonArray ms)
                    for (var e : ms) alerts.add(e.getAsJsonObject().get("mod").getAsString());
            } catch (RuntimeException ignored) {
            }
            u.add("alertMods", alerts);
            o.add("updates", u);
        }
        // crash-free streaks: for each server mod crashes ever blamed, how long its current version has gone without one
        if (m != null && h != null) {
            long now = System.currentTimeMillis();
            Map<String, Long> lastBlamed = new HashMap<>();
            Map<String, List<Long>> times = new HashMap<>();
            try {
                Map<String, Long> when = new HashMap<>();
                for (IncidentView v : ev.incidentViews) when.put(v.id(), v.timeMs());
                List<IncidentView> crashes = ev.incidentViews.stream().filter(v -> !"report".equals(v.category())).toList();
                for (var e : ev.incidentService.causesFor(crashes).entrySet()) {
                    long t = when.getOrDefault(e.getKey(), 0L);
                    for (String k : e.getValue().keySet())
                        if (k.startsWith("mod:")) times.computeIfAbsent(k.substring(4), x -> new ArrayList<>()).add(t);
                }
            } catch (RuntimeException ignored) {
            }
            Map<String, String> installed = m.serverMods();
            JsonArray st = new JsonArray();
            for (var e : times.entrySet()) {
                String mod = e.getKey(), version = installed.get(mod);
                if (version == null) continue;   // not on the server (a client-only mod)
                long since = h.versionSince(mod, version), last = Collections.max(e.getValue());
                long onThis = e.getValue().stream().filter(t -> t >= since).count();
                JsonObject x = new JsonObject();
                x.addProperty("mod", mod);
                x.addProperty("version", version);
                x.addProperty("sinceMs", since);
                x.addProperty("lastBlamedMs", last);
                x.addProperty("blamedOnThisVersion", onThis);
                x.addProperty("blamedTotal", e.getValue().size());
                x.addProperty("cleanMs", Math.max(0, now - Math.max(since, onThis > 0 ? last : since)));
                st.add(x);
            }
            o.add("stability", st);
        }
        var cp = ev.clientPack;
        if (cp != null) {
            JsonObject p = cp.json();
            if (p.has("setting") && !p.get("setting").getAsString().equals(ev.cfg.clientPack)) {
                p = new JsonObject();   // the setting changed since: the old result is for another pack
            }
            p.addProperty("configured", ev.cfg.clientPack);
            p.addProperty("running", ev.packCompareSince.get() != 0);
            var cfo = ev.curseForge;
            p.addProperty("curseforgeKeySet", cfo != null && cfo.hasKey());
            o.add("clientPack", p);
        }
        return o;
    }

    @Override
    public void clientUploadAccepted(String incidentId) {
        ev.writer.execute(ev::refreshSuspects);
        DiscordService d = ev.discord;
        if (d != null) d.touch(incidentId);   // new client-only crash, or more evidence for an existing incident
    }

    @Override
    public void analysisChanged() {
        ev.writer.execute(ev::refreshSuspects);
    }

    @Override
    public JsonObject digest(int days) {
        return ev.digestJson(days);
    }

    @Override
    public JsonObject ignoredReasons() {
        JsonObject o = new JsonObject();
        DisconnectFeed f = ev.feed;
        Map<String, Long> hits = f == null ? Map.of() : f.ignoredHits();
        JsonArray ps = new JsonArray();
        for (String p : List.copyOf(ev.cfg.ignoredReasons)) {
            JsonObject j = new JsonObject();
            j.addProperty("pattern", p);
            j.addProperty("hits", hits.getOrDefault(p, 0L));
            try {
                if (IgnoredReasons.hidesErrors(p)) j.addProperty("hidesErrors", true);
            } catch (RuntimeException bad) {
                j.addProperty("broken", true);
            }
            ps.add(j);
        }
        o.add("patterns", ps);
        JsonArray recent = new JsonArray();
        if (f != null) for (var x : f.lastIgnored()) {
            JsonObject j = new JsonObject();
            j.addProperty("atMs", x.atMs());
            j.addProperty("reason", x.reason());
            if (x.pattern() != null) j.addProperty("pattern", x.pattern());
            recent.add(j);
        }
        o.add("recent", recent);
        JsonArray defs = new JsonArray();
        ForensicsConfig.DEFAULT_IGNORED.forEach(defs::add);
        o.add("defaults", defs);
        o.addProperty("since", ev.runStartMs);
        return o;
    }

    @Override
    public JsonObject settings() {
        JsonObject o = new JsonObject();
        o.add("config", ev.cfg.schema());
        var cfo = ev.curseForge;
        JsonObject cfj = new JsonObject();
        cfj.addProperty("keySet", cfo != null && cfo.hasKey());
        if (cfo != null && cfo.hasKey()) cfj.addProperty("keyHint", cfo.keyHint());
        cfj.addProperty("source", ev.cfg.modSource);
        o.add("curseforge", cfj);
        DiscordService d = ev.discord;
        if (d != null) {
            JsonObject ds = d.settings().panelJson();
            ds.addProperty("status", d.statusLine());
            String inv = d.inviteUrl();
            if (inv != null) ds.addProperty("inviteUrl", inv);
            JsonObject rb = d.reportButtonInfo();
            if (rb != null) ds.add("reportButton", rb);
            o.add("discord", ds);
        }
        return o;
    }

    @Override
    public JsonObject saveSettings(JsonObject edits, String by) {
        if (ev.feed == null) throw new Refused("CrashForensics is not active.");
        if (edits == null || edits.size() == 0) throw new Refused("Nothing to save.");
        if (edits.size() > 80) throw new Refused("Too many changes at once.");
        synchronized (ev) {
            Path f = ev.root.resolve("config.json");
            try {
                ForensicsConfig.writeEdits(f, edits);
            } catch (IllegalArgumentException e) {
                throw new Refused(e.getMessage());
            } catch (IOException | RuntimeException e) {
                throw new Refused("Could not save config.json (" + e.getClass().getSimpleName() + "). Nothing was changed.");
            }
            List<String> lines = new ArrayList<>(ev.applyConfigFile(true));
            // values outside the allowed range were set to the nearest allowed one when loading: write that back so file and panel agree
            JsonObject fix = new JsonObject();
            JsonObject now = ev.cfg.schema();
            for (var sec : now.getAsJsonArray("sections"))
                for (var fe : sec.getAsJsonObject().getAsJsonArray("fields")) {
                    JsonObject fo = fe.getAsJsonObject();
                    String name = fo.get("name").getAsString();
                    if (edits.has(name) && fo.has("value") && !ev.sameValue(edits.get(name), fo.get("value"))) {
                        fix.add(name, fo.get("value"));
                        lines.add(ForensicsConfig.fileName(name) + " was set to the nearest allowed value, " + fo.get("value") + ".");
                    }
                }
            if (fix.size() > 0) try {
                ForensicsConfig.writeEdits(f, fix);
            } catch (IOException | RuntimeException ignored) {
            }
            // a new client pack is compared right away (needs the CurseForge key); otherwise it waits up to 12 hours
            if (edits.has("clientPack") && !ev.cfg.clientPack.isEmpty() && ev.curseForge != null && ev.curseForge.hasKey() && ev.compareClientPack())
                lines.add("Comparing with the new client pack (Mods tab)...");
            ev.writer.execute(ev::refreshSuspects);
            if (edits.has("modSource") && ev.cfg.modUpdateCheck) {   // the list should come from the new source right away
                ev.lastUpdateCheckTryMs = 0;
                ev.checkModUpdates();
            }
            CrashForensics.LOGGER.info("[CrashForensics] settings changed in the panel by {}: {}", by, String.join(", ", edits.keySet().stream().map(ForensicsConfig::fileName).toList()));
            AuditLog.note(by, "panel", "settings-save", "", String.join(", ", edits.keySet()));
            JsonObject o = new JsonObject();
            JsonArray la = new JsonArray();
            lines.forEach(la::add);
            o.add("lines", la);
            o.add("settings", settings());
            return o;
        }
    }

    @Override
    public JsonObject saveDiscordSettings(JsonObject edits, String by) {
        DiscordService d = ev.discord;
        if (d == null) throw new Refused("Discord is not available.");
        synchronized (ev) {
            DiscordSettings s = d.settings();
            try {
                s.applyPanel(edits);
            } catch (IllegalArgumentException e) {
                throw new Refused(e.getMessage());
            }
            try {
                s.save(ev.root);
            } catch (IOException e) {
                throw new Refused("Could not save discord.json. Nothing was changed.");
            }
            d.apply(s);
            boolean tok = edits.has("botToken") && !edits.get("botToken").getAsString().isBlank();
            CrashForensics.LOGGER.info("[CrashForensics] Discord settings changed in the panel by {}{}", by, tok ? " (new bot token)" : edits.has("removeToken") ? " (bot token removed)" : "");
            AuditLog.note(by, "panel", "discord-settings-save", "", String.join(", ", edits.keySet()));
            JsonObject o = new JsonObject();
            JsonArray la = new JsonArray();
            la.add("discord.json saved. " + d.statusLine());
            o.add("lines", la);
            o.add("settings", settings());
            return o;
        }
    }

    @Override
    public JsonObject discordTest() {
        DiscordService d = ev.discord;
        if (d == null) throw new Refused("Discord is not available.");
        return d.test();
    }

    @Override
    public JsonObject testIgnored(String text) {
        JsonObject o = new JsonObject();
        var rf = new ReasonFilter(List.copyOf(ev.cfg.ignoredReasons), s -> {
        });
        String t = text == null ? "" : text.strip();
        String p = rf.matchingPattern(t);
        o.addProperty("ignored", p != null);
        if (p != null) o.addProperty("pattern", p);
        o.addProperty("kind", rf.classify(t).key());
        return o;
    }

    @Override
    public JsonObject changeIgnoredReasons(String action, String pattern, String by) {
        DisconnectFeed f = ev.feed;
        if (f == null) throw new Refused("CrashForensics is not active.");
        synchronized (ev) {
            List<String> list = new ArrayList<>(ev.cfg.ignoredReasons);
            String msg;
            switch (action) {
                case "add" -> {
                    String p;
                    try {
                        p = IgnoredReasons.check(pattern);
                    } catch (IllegalArgumentException e) {
                        throw new Refused(e.getMessage());
                    }
                    if (list.contains(p)) throw new Refused("That message is already ignored.");
                    if (list.size() >= IgnoredReasons.MAX)
                        throw new Refused("There are already " + IgnoredReasons.MAX + " ignored messages.");
                    list.add(p);
                    msg = IgnoredReasons.hidesErrors(p) ? "Added. Note: it also hides timeouts or network errors." : "Added. Matching disconnects are no longer recorded.";
                }
                case "remove" -> {
                    if (!list.remove(pattern)) throw new Refused("That entry is not in the list any more.");
                    msg = "Removed. Matching disconnects are recorded again.";
                }
                case "reset" -> {
                    list = new ArrayList<>(ForensicsConfig.DEFAULT_IGNORED);
                    msg = "Back to the default list.";
                }
                default -> throw new Refused("unknown action");
            }
            try {
                IgnoredReasons.save(ev.root.resolve("config.json"), list);
            } catch (IOException e) {
                throw new Refused("Could not save config.json (" + e.getMessage() + "). Nothing was changed.");
            }
            ev.cfg.ignoredReasons = new ArrayList<>(list);
            f.reloadFilter(s -> CrashForensics.LOGGER.warn("[CrashForensics] {}", s));
            CrashForensics.LOGGER.info("[CrashForensics] ignored disconnect messages changed by {}: {} {}", by, action, action.equals("reset") ? "" : pattern.replaceAll("[\\p{Cntrl}]", "?"));
            AuditLog.note(by, "panel", "ignored-messages", "", action);
            JsonObject o = ignoredReasons();
            o.addProperty("message", msg);
            return o;
        }
    }

    @Override
    public String linkRole(UUID id) {
        String r = ev.panelRoles.get(id);
        if (r != null) return r;
        MinecraftServer srv = ev.server;
        StaffCheck sc = ev.staffCheck;
        if (srv != null)
            srv.execute(ev::refreshPanelRoles);   // not known yet: decide from the op list for now
        return sc == null || srv == null ? "none" : sc.offlineRole(srv, id, "");
    }

    @Override
    public JsonObject access() {
        JsonObject o = new JsonObject();
        JsonArray a = new JsonArray();
        LinkStore ls = ev.links;
        if (ls != null) for (LinkStore.LinkInfo l : ls.links()) {
            JsonObject j = new JsonObject();
            j.addProperty("id", l.id().toString());
            j.addProperty("name", l.name());
            j.addProperty("role", ev.panelRoles.getOrDefault(l.id(), "unknown"));
            boolean online = false;
            for (PanelHost.Who w : ev.liveState.players()) if (w.id().equals(l.id())) online = true;
            j.addProperty("online", online);
            j.addProperty("createdMs", l.createdMs());
            j.addProperty("lastUsedMs", l.lastUsedMs());
            j.addProperty("expiresMs", l.expiresMs());
            a.add(j);
        }
        o.add("links", a);
        // roles given here to players who have no panel link yet (maybe not even joined)
        JsonArray pend = new JsonArray();
        var gr = ev.givenRoles;
        if (gr != null) {
            java.util.Set<UUID> linked = new java.util.HashSet<>();
            if (ls != null) for (LinkStore.LinkInfo l : ls.links()) linked.add(l.id());
            MinecraftServer srv = ev.server;
            Path playerData = srv == null ? null : srv.getWorldPath(net.minecraft.world.level.storage.LevelResource.PLAYER_DATA_DIR);
            for (var g : gr.all()) {
                if (linked.contains(g.id())) continue;
                JsonObject j = new JsonObject();
                j.addProperty("id", g.id().toString());
                j.addProperty("name", g.name());
                j.addProperty("role", g.role());
                j.addProperty("by", g.by());
                j.addProperty("atMs", g.atMs());
                j.addProperty("joined", playerData != null && java.nio.file.Files.isRegularFile(playerData.resolve(g.id() + ".dat")));
                pend.add(j);
            }
        }
        o.add("pending", pend);
        o.addProperty("linkDays", ev.cfg.panelLongLinkDays);
        StaffCheck sc = ev.staffCheck;
        o.addProperty("luckPerms", sc != null && sc.usesLuckPerms());
        o.addProperty("staffPermission", ev.cfg.panelStaffPermission);
        o.addProperty("adminPermission", ev.cfg.panelAdminPermission);
        o.addProperty("staffOpLevel", ev.cfg.panelStaffFallbackLevel);
        o.addProperty("adminOpLevel", ev.cfg.panelAdminFallbackLevel);
        o.addProperty("helperPermission", ev.cfg.panelHelperPermission);
        o.addProperty("helperOpLevel", ev.cfg.panelHelperFallbackLevel);
        o.addProperty("sharedActions", ev.cfg.panelSharedTokenActions);
        return o;
    }

    @Override
    public String setRole(String who, String role, UUID byId, String by) {
        StaffCheck sc = ev.staffCheck;
        if (sc == null || !sc.usesLuckPerms()) throw new Refused("Roles can only be changed here with LuckPerms installed. Without it, operator levels decide.");
        if (!java.util.List.of("admin", "staff", "helper", "none", "auto").contains(role)) throw new Refused("bad role");
        UUID id;
        String name = who == null ? "" : who.strip();
        try {
            id = UUID.fromString(name);
            name = "";
        } catch (IllegalArgumentException e) {
            if (!name.matches("[A-Za-z0-9_]{1,16}")) throw new Refused("Give a Minecraft name or a UUID.");
            MinecraftServer srv = ev.server;
            var profile = srv == null || srv.getProfileCache() == null ? java.util.Optional.<com.mojang.authlib.GameProfile>empty() : srv.getProfileCache().get(name);
            if (profile.isEmpty()) throw new Refused("No Minecraft account is called " + name + ".");
            id = profile.get().getId();
            name = profile.get().getName();
        }
        if (id.equals(byId)) throw new Refused("You cannot change your own role here (so you cannot lock yourself out). Ask another admin, or use LuckPerms.");
        if (name.isEmpty()) {
            LinkStore ls = ev.links;
            if (ls != null) for (LinkStore.LinkInfo l : ls.links()) if (l.id().equals(id)) name = l.name();
        }
        try {
            sc.setRole(id, role).get(10, java.util.concurrent.TimeUnit.SECONDS);
        } catch (java.util.concurrent.ExecutionException e) {
            throw new Refused(e.getCause() == null ? "LuckPerms refused the change." : e.getCause().getMessage());
        } catch (Exception e) {
            throw new Refused("LuckPerms did not answer in time; check with /lp user " + (name.isEmpty() ? id : name) + " info.");
        }
        var gr = ev.givenRoles;
        if (gr != null) gr.record(id, name, role, by, System.currentTimeMillis());
        if (!role.equals("auto")) ev.panelRoles.computeIfPresent(id, (k, v) -> role);   // their link follows at once; the 30 s check confirms it
        MinecraftServer srv = ev.server;
        if (srv != null) srv.execute(ev::refreshPanelRoles);
        String shown = name.isEmpty() ? id.toString() : name;
        CrashForensics.LOGGER.info("[CrashForensics] role of {} set to {} in LuckPerms from the panel by {}", shown, role, by);
        AuditLog.note(by, "panel", "role", shown, role);
        return switch (role) {
            case "auto" -> shown + ": the CrashForensics permissions were removed; their LuckPerms groups or op level decide again.";
            case "none" -> shown + " has no panel access any more (also not as an operator).";
            default -> shown + " is now " + role + ".";
        };
    }

    @Override
    public void revokeLink(UUID id, String by) {
        LinkStore ls = ev.links;
        if (ls == null || !ls.revoke(id)) throw new Refused("That link no longer exists.");
        ev.panelRoles.remove(id);
        CrashForensics.LOGGER.info("[CrashForensics] panel link {} revoked in the panel by {}", id, by);
        AuditLog.note(by, "panel", "link-revoke", "link " + id, "");
    }

    @Override
    public void deleteChange(String kind, long atMs, String by) {
        boolean ok = switch (kind) {
            case "mods" -> {
                var h = ev.modHistory;
                yield h != null && h.delete(atMs);
            }
            case "configs" -> {
                var h = ev.configHistory;
                yield h != null && h.delete(atMs);
            }
            default -> false;
        };
        if (!ok) throw new Refused("That change is not in the history any more.");
        CrashForensics.LOGGER.info("[CrashForensics] {} change of {} deleted from the history by {}", kind.equals("mods") ? "mod" : "config", Instant.ofEpochMilli(atMs), by);
        AuditLog.note(by, "panel", "history-delete", "", kind);
    }

    @Override
    public String sendDigest(int days, String by) {
        DiscordService d = ev.discord;
        if (d == null) throw new Refused("Discord is not set up.");
        if (!d.sendDigest(days))
            throw new Refused("The bot or the summary channel is not set up (Settings, Discord).");
        CrashForensics.LOGGER.info("[CrashForensics] {} summary sent to Discord from the panel by {}", days == 1 ? "24-hour" : "7-day", by);
        AuditLog.note(by, "panel", "digest-send", "", "");
        return "Summary sent to Discord.";
    }

    @Override
    public String playerReport(String name, String uuid, String text) {
        return ev.reportFromOtherThread(name, uuid, text);
    }

    @Override
    public String setCurseForgeKey(String key, String by) {
        var cfo = ev.curseForge;
        if (cfo == null) throw new Refused("Not active.");
        try {
            cfo.setKey(key);
        } catch (IllegalArgumentException e) {
            CrashForensics.LOGGER.info("[CrashForensics] CurseForge API key from the panel by {} refused ({} characters): {}", by, key == null ? 0 : key.strip().length(), e.getMessage());
            throw new Refused(e.getMessage());
        } catch (IOException e) {
            throw new Refused("Could not save curseforge.json.");
        }
        CrashForensics.LOGGER.info("[CrashForensics] CurseForge API key {} by {} ({}; the key itself is never logged)", key == null || key.isBlank() ? "removed" : "set", by, cfo.hasKey() ? cfo.keyHint() : "none");
        AuditLog.note(by, "panel", "curseforge-key", "", key == null || key.isBlank() ? "removed" : "set");
        if (key != null && !key.isBlank()) {
            ev.lastUpdateCheckTryMs = 0;
            ev.checkModUpdates();
            return "Key saved. Checking CurseForge now; the list updates in a few seconds.";
        }
        return "Key removed.";
    }

    @Override
    public String setPackSide(long projectId, String side, String by) {
        var cp = ev.clientPack;
        if (cp == null) throw new Refused("Not active.");
        try {
            cp.setSide(projectId, side);
        } catch (IllegalArgumentException e) {
            throw new Refused(e.getMessage());
        } catch (IOException e) {
            throw new Refused("Could not save client-pack-sides.json.");
        }
        CrashForensics.LOGGER.info("[CrashForensics] client pack: project {} marked {} by {}", projectId, side == null || side.isEmpty() ? "(unmarked)" : side, by);
        AuditLog.note(by, "panel", "pack-mark", "", "project " + projectId + ": " + (side == null || side.isEmpty() ? "auto" : side));
        return side == null || side.isEmpty() ? "Mark removed." : side.equals("ignore") ? "Ignored: this difference is hidden from now on."
                : "Marked as " + (side.equals("both") ? "needed on both sides" : side + " only") + ".";
    }

    @Override
    public String askForLog(String id, String by) {
        return ev.askForLog(id, by);
    }

    @Override
    public String takeAskedLog(String request, String name) {
        ForensicsEvents.Ask a = request == null ? null : ev.asks.get(request);
        if (a == null || System.currentTimeMillis() - a.createdMs() > 7 * 86_400_000L || !a.player().equalsIgnoreCase(name))
            throw new Refused("This request is unknown or expired.");
        ev.asks.remove(request);
        return a.incidentId();
    }

    @Override
    public String maintenance(int minutes, String by) {
        return ev.setMaintenance(Math.max(0, minutes), by);
    }

    @Override
    public JsonObject maintenanceJson() {
        Maintenance m = ev.maintenance;
        return m == null ? new JsonObject() : m.json(System.currentTimeMillis());
    }

    @Override
    public JsonObject insights() {
        long now = System.currentTimeMillis(), day = 86_400_000L;
        List<IncidentView> crashes = ev.incidentViews.stream().filter(v -> !"report".equals(v.category())).toList();
        Map<String, Map<String, String>> causes;
        try {
            causes = ev.incidentService.causesFor(crashes);
        } catch (RuntimeException e) {
            causes = Map.of();
        }
        Map<String, Long> when = new HashMap<>();
        for (IncidentView v : crashes) when.put(v.id(), v.timeMs());
        // cause key -> its incidents, and a title for it
        Map<String, List<String>> byCause = new HashMap<>();
        Map<String, String> titles = new HashMap<>();
        for (var e : causes.entrySet())
            for (var c : e.getValue().entrySet()) {
                byCause.computeIfAbsent(c.getKey(), k -> new ArrayList<>()).add(e.getKey());
                titles.putIfAbsent(c.getKey(), c.getValue());
            }
        JsonObject o = new JsonObject();
        // probably fixed: still open incidents whose cause has not come back for 14 days after a change (30 days without)
        JsonArray sugg = new JsonArray();
        var mh = ev.modHistory;
        for (var e : byCause.entrySet()) {
            List<String> open = e.getValue().stream().filter(id -> {
                String s = ev.incidentService.status(id);
                return s == null || s.isEmpty() || s.equals("new") || s.equals("investigating");
            }).toList();
            if (open.isEmpty()) continue;
            long lastSeen = e.getValue().stream().mapToLong(id -> when.getOrDefault(id, 0L)).max().orElse(0);
            String key = e.getKey();
            long changed = mh == null ? 0 : mh.changedAfter(key.startsWith("mod:") ? key.substring(4) : null, lastSeen);
            String why;
            if (changed > 0 && now - lastSeen >= 14 * day)
                why = key.startsWith("mod:") ? "the mod changed afterwards and it has not happened since" : "mods changed afterwards and it has not happened since";
            else if (now - lastSeen >= 30 * day) why = "it has not happened for 30 days";
            else continue;
            JsonObject s = new JsonObject();
            s.addProperty("key", key);
            s.addProperty("title", titles.getOrDefault(key, key));
            s.addProperty("lastSeenMs", lastSeen);
            if (changed > 0) s.addProperty("changedMs", changed);
            s.addProperty("why", why);
            JsonArray ids = new JsonArray();
            open.forEach(ids::add);
            s.add("open", ids);
            sugg.add(s);
        }
        o.add("probablyFixed", sugg);
        // top causes per week, the last 8 weeks (oldest first)
        int weeks = 8;
        long start = now - weeks * 7 * day;
        JsonArray starts = new JsonArray();
        for (int w = 0; w < weeks; w++) starts.add(start + w * 7 * day);
        List<Map.Entry<String, int[]>> rows = new ArrayList<>();
        for (var e : byCause.entrySet()) {
            int[] c = new int[weeks];
            int total = 0;
            for (String id : e.getValue()) {
                long t = when.getOrDefault(id, 0L);
                if (t < start) continue;
                c[(int) Math.min(weeks - 1, (t - start) / (7 * day))]++;
                total++;
            }
            if (total > 0) rows.add(Map.entry(e.getKey(), c));
        }
        rows.sort((a, b) -> Integer.compare(java.util.Arrays.stream(b.getValue()).sum(), java.util.Arrays.stream(a.getValue()).sum()));
        JsonArray trend = new JsonArray();
        for (var r : rows.subList(0, Math.min(5, rows.size()))) {
            JsonObject x = new JsonObject();
            x.addProperty("key", r.getKey());
            x.addProperty("title", titles.getOrDefault(r.getKey(), r.getKey()));
            JsonArray c = new JsonArray();
            for (int n : r.getValue()) c.add(n);
            x.add("counts", c);
            trend.add(x);
        }
        JsonObject tr = new JsonObject();
        tr.add("weeks", starts);
        tr.add("causes", trend);
        o.add("trends", tr);
        return o;
    }

    @Override
    public String deletePlayer(String name, String by) {
        if (name == null || !name.matches("[A-Za-z0-9_]{1,16}")) throw new Refused("bad player name");
        List<String> ids = ev.incidentViews.stream().filter(v -> name.equalsIgnoreCase(v.name())).map(IncidentView::id).toList();
        int n = 0;
        for (String id : ids) {
            try {
                ev.incidentService.deleteIncident(id);
                DiscordService d = ev.discord;
                if (d != null) d.deleted(id);
                n++;
            } catch (RuntimeException ignored) {
            }
        }
        var mi = ev.modInventory;
        boolean mods = mi != null && mi.removeClient(name);
        ev.asks.values().removeIf(a -> a.player().equalsIgnoreCase(name));
        CrashForensics.LOGGER.info("[CrashForensics] all data of player {} deleted by {}: {} incident(s) and bug report(s){}", name, by, n, mods ? ", mod list" : "");
        AuditLog.note(by, "panel", "player-delete", name, n + " incident(s) and report(s)" + (mods ? ", mod list" : ""));
        ev.writer.execute(ev::refreshSuspects);
        return "Deleted " + n + (n == 1 ? " incident or bug report" : " incidents and bug reports") + (mods ? " and the mod list" : "") + " of " + name
                + ". Copies in the archive folder (crash-forensics/archive) and in Discord posts are not touched.";
    }

    @Override
    public JsonObject player(String name) {
        if (name == null || !name.matches("[A-Za-z0-9_]{1,16}")) throw new Refused("bad player name");
        long now = System.currentTimeMillis();
        JsonObject o = new JsonObject();
        o.addProperty("name", name);
        // the newest incidents of this player (newest first): their UUID and system
        List<IncidentView> mine = ev.incidentViews.stream().filter(v -> name.equalsIgnoreCase(v.name()))
                .sorted(Comparator.comparingLong(IncidentView::timeMs).reversed()).limit(15).toList();
        String uuid = mine.stream().map(IncidentView::uuid).filter(u -> u != null && !u.isEmpty()).findFirst().orElse("");
        if (!uuid.isEmpty()) o.addProperty("uuid", uuid);
        PlayerTrail t = ev.liveByName.get(ForensicsEvents.key(name));
        boolean online = t != null && t.closedMs() == 0;
        o.addProperty("online", online);
        if (t != null) {
            JsonObject tmp = new JsonObject();
            IncidentBuilder.addTrail(tmp, t.snapshot(), now);
            if (tmp.get("trail") instanceof JsonObject tr && tr.has("actions")) o.add("actions", tr.get("actions"));
            if (tmp.has("lastKnown")) o.add("lastKnown", tmp.get("lastKnown"));
            o.addProperty("sessionMs", Math.max(0, now - t.joinedMs()));
            if (!online) o.addProperty("leftMs", t.closedMs());
        }
        var mi = ev.modInventory;
        if (mi != null) {
            JsonObject diff = mi.diffFor(name, uuid, now);
            if (diff != null) o.add("modDiff", diff);
        }
        for (IncidentView v : mine) {
            try {
                JsonObject d = ev.incidentService.detail(v.id());
                if (d.get("session") instanceof JsonObject s) {
                    o.add("session", s);
                    o.addProperty("sessionFrom", v.id());
                    break;
                }
            } catch (RuntimeException ignored) {
            }
        }
        return o;
    }

    @Override
    public String compareClientPack(String by) {
        if (ev.cfg.clientPack.isEmpty())
            throw new Refused("Set the client pack first (Settings, config.json, General, clientPack).");
        var cfo = ev.curseForge;
        if (cfo == null || !cfo.hasKey()) throw new Refused("This needs the CurseForge API key (Settings).");
        if (!ev.compareClientPack())
            throw new Refused("A comparison is running or ran less than a minute ago. Wait a moment.");
        CrashForensics.LOGGER.info("[CrashForensics] client pack comparison started from the panel by {}", by);
        AuditLog.note(by, "panel", "pack-compare", "", "");
        return "Comparing with the client pack... this can take a minute while its manifest downloads.";
    }

    @Override
    public void dismissConnection(String id, String by) {
        if (id == null || !id.matches("[0-9a-f]{8,16}")) throw new Refused("bad id");
        IncidentWriter w = ev.writer;
        if (w == null) throw new Refused("Not active.");
        ev.dismissedConnections();
        if (ev.dismissedConn.size() >= 2000) throw new Refused("Too many dismissed connections.");
        ev.dismissedConn.add(id);
        w.execute(() -> {
            ev.saveDismissedConnections();
            ev.refreshSuspects();
        });
        CrashForensics.LOGGER.info("[CrashForensics] connection {} dismissed by {}", id, by);
        AuditLog.note(by, "panel", "connection-dismiss", "", id);
    }

    @Override
    public JsonObject logWatch() {
        var lw = ev.logWatch;
        JsonObject o = lw == null ? new JsonObject() : lw.json(System.currentTimeMillis());
        o.addProperty("enabled", lw != null && ev.cfg.logWatch);
        return o;
    }

    @Override
    public void logWatchChange(String key, String action, String by) {
        var lw = ev.logWatch;
        if (lw == null) throw new Refused("The server log watch is not running.");
        boolean ok = switch (action) {
            case "mute" -> lw.mute(key, true, System.currentTimeMillis());
            case "unmute" -> lw.mute(key, false, System.currentTimeMillis());
            case "delete" -> lw.delete(key);
            default -> throw new Refused("Unknown action.");
        };
        if (!ok) throw new Refused("That problem is not in the list any more.");
        CrashForensics.LOGGER.info("[CrashForensics] server log problem {} by {}: {}", action.equals("delete") ? "deleted" : action + "d", by, key.length() > 120 ? key.substring(0, 120) : key);
        AuditLog.note(by, "panel", "logwatch-" + action, "", action);
    }

    @Override
    public String sparkRun(String what, String by) {
        MinecraftServer srv = ev.server;
        if (srv == null) throw new Refused("The server is not running.");
        if (!SparkBridge.installed()) throw new Refused("spark is not installed on this server.");
        CompletableFuture<Boolean> f = new CompletableFuture<>();
        srv.execute(() -> {
            try {
                f.complete(ev.sparkFor(null, what.equals("heap") ? "heap" : "profile", false, by));
            } catch (RuntimeException e) {
                f.completeExceptionally(e);
            }
        });
        boolean ok;
        try {
            ok = f.get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            throw new Refused("The server is busy; try again in a moment.");
        }
        if (!ok) throw new Refused("spark is already running something; wait until it is done.");
        CrashForensics.LOGGER.info("[CrashForensics] spark {} started from the panel by {}", what.equals("heap") ? "heap summary" : "profile", by);
        AuditLog.note(by, "panel", "spark", "", what);
        return what.equals("heap") ? "Heap summary started; its link appears here in a few seconds." : "Profile started for " + ev.cfg.sparkProfileSeconds + " s; its link appears here when it is done.";
    }

    @Override
    public String postReportButton(String by) {
        DiscordService d = ev.discord;
        if (d == null) throw new Refused("Discord is not available.");
        String r = d.postReportButton();
        CrashForensics.LOGGER.info("[CrashForensics] bug report button message posted to Discord from the panel by {}", by);
        AuditLog.note(by, "panel", "report-button-post", "", "");
        return r;
    }

    @Override
    public JsonObject serverInfo() {
        JsonObject o = new JsonObject();
        JsonObject d = ev.diskWatch.json();
        if (d != null) o.add("disk", d);
        var sl = ev.startupLog;
        if (sl != null) o.add("startups", sl.json());
        JsonObject rt = ev.runtimeWatch.json();
        if (rt != null) o.add("runtime", rt);
        JsonObject sp = new JsonObject();
        sp.addProperty("installed", SparkBridge.installed());
        sp.addProperty("busy", ev.spark.busy());
        JsonObject lv = ev.sparkLive;
        if (lv != null) sp.add("live", lv);
        JsonArray runs = new JsonArray();
        for (JsonObject r : ev.sparkRuns) runs.add(r.deepCopy());
        sp.add("runs", runs);
        o.add("spark", sp);
        return o;
    }

    @Override
    public JsonObject lastModChange() {
        var h = ev.modHistory;
        if (h == null) return null;
        var all = h.json(ev.incidentViews, System.currentTimeMillis());
        return all.isEmpty() ? null : all.get(0).getAsJsonObject();
    }

    @Override
    public JsonObject modRules() {
        var m = ev.modInventory;
        return m == null ? new JsonObject() : m.modRulesJson();
    }

    @Override
    public String saveModRule(JsonObject rule) {
        var m = ev.modInventory;
        if (m == null) throw new Refused("Mod rules are not available.");
        return m.saveModRule(rule);
    }

    @Override
    public void deleteModRule(String id) {
        var m = ev.modInventory;
        if (m == null) throw new Refused("Mod rules are not available.");
        m.deleteModRule(id);
    }

    @Override
    public void dismissSuspect(String kind, String dim, int cx, int cz, String by) {
        dismissSuspect(kind, dim, cx, cz, by, false);
    }

    @Override
    public void dismissSuspect(String kind, String dim, int cx, int cz, String by, boolean delete) {
        var b = ev.suspectBoard;
        if (b == null) return;
        b.dismiss(kind, dim, cx, cz, by, delete);
        ev.republishSuspects(null); // cheap JSON work, done now so the panel sees it at once
    }

    @Override
    public void restoreSuspect(String kind, String dim, int cx, int cz) {
        var b = ev.suspectBoard;
        if (b == null) return;
        b.restore(kind, dim, cx, cz);
        ev.republishSuspects(null); // cheap JSON work, done now so the panel sees it at once
    }

    @Override
    public JsonArray dismissedSuspects() {
        var b = ev.suspectBoard;
        return b == null ? new JsonArray() : b.dismissedJson();
    }

    @Override
    public boolean actionsEnabled() {
        return ev.cfg.panelActionsEnabled;
    }

    @Override
    public String requestTeleport(UUID player, String dim, int x, int z) {
        for (PanelHost.Who w : ev.liveState.players())
            if (w.id().equals(player)) return queueTeleport(w, dim, x, z, "Teleporting you.");
        return "You are not online in the game right now, so there is nobody to teleport.";
    }

    private String queueTeleport(PanelHost.Who w, String dim, int x, int z, String ok) {
        if (ev.panelCommands.size() >= ev.PANEL_COMMAND_QUEUE_CAP)
            return "Too many queued actions, try again in a moment.";
        // dim matches [a-z0-9_.-]+:[a-z0-9_./-]+ and x/z are integers (validated by the panel).
        // Safe mode: /spreadplayers puts the player on solid ground at the top of the column (no spectator mode, no
        // suffocating in rock). Not tested across dimensions yet; if it misbehaves, set panelTeleportSafe=false (plain tp, same height).
        String cmd = ev.cfg.panelTeleportSafe
                ? "execute in " + dim + " run spreadplayers " + x + " " + z + " 0 2 false @s"
                : "execute in " + dim + " run tp @s " + x + " ~ " + z;
        ev.panelCommands.add(new ForensicsEvents.QueuedAction(w.id(), cmd));
        return ok;
    }
}
