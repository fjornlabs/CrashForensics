package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.DayOfWeek;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * What goes to Discord and when. Runs on its own thread, never the game thread.
 * <ul>
 *   <li>A new incident is posted after delaySeconds (so logs and analysis are in), only from minSeverity up. Server
 *       crashes and client-only crashes have their own switches.</li>
 *   <li>Later changes (logs, analysis, fixes, status, severity) edit the post (collected over 15 s). An incident that was
 *       below minSeverity is posted once it rises above it. A deleted incident deletes its post.</li>
 *   <li>Chunk and mod alerts go to the alert channel; the digest goes out daily or weekly at digestHourUtc.</li>
 * </ul>
 * Which message belongs to which incident is kept in discord-state.json (bounded), so edits still work after a restart.
 */
public final class DiscordService {
    private static final int MAX_POSTS = 1000;
    private static final long DEBOUNCE_MS = 15_000;

    /**
     * What the service needs from the mod. All calls must be thread-safe.
     */
    public interface Host {
        List<IncidentView> views();

        /**
         * A fresh copy of the suspects report, or null.
         */
        JsonElement suspects();

        /**
         * Panel link to an incident (no token), or null when no public panel address is set.
         */
        String incidentLink(String id);

        String panelLink();

        /**
         * One line about server health for the digest, or null.
         */
        String healthLine();

        /**
         * The summary of the last `days` days (see WeeklyDigest).
         */
        JsonObject digest(int days);

        /**
         * For /status: tps, tpsValue, players, upFor, lastServerCrash. Null when unknown.
         */
        default JsonObject liveStatus() {
            return null;
        }

        /**
         * The server folder (for Simple Discord Link's account file).
         */
        default Path gameDir() {
            return null;
        }

        /**
         * Fixes or logs changed from Discord: alerts may need a new calculation.
         */
        default void analysisChanged() {
        }

        /**
         * A bug report sent with the Discord form; returns the incident id or throws Refused. Blocks briefly.
         */
        /** Staff ask the incident's player for their log (Discord button). Returns a message. */
        default String askForLog(String id, String by) {
            throw new Refused("Not available.");
        }

        default String playerReport(String name, String uuid, String text) {
            throw new Refused("Bug reports are not available.");
        }
    }

    private record Post(String channel, String message, int hash, boolean pinged, long atMs) {
    }

    private final Path root;
    private final IncidentService incidents;
    private final Host host;
    private final Consumer<String> log;
    private final Consumer<String> info;
    private final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "CrashForensics-DiscordPosts");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, ScheduledFuture<?>> pending = new ConcurrentHashMap<>();
    private final Map<String, Long> firstSeen = new ConcurrentHashMap<>();
    private final Map<String, Post> posts = new LinkedHashMap<>();   // guarded by this
    private long lastDigestMs;                                         // guarded by this
    private String buttonChannel = "", buttonMessage = "";             // the bug report button message; guarded by this
    private volatile DiscordSettings settings;
    private volatile DiscordBot bot;
    private volatile String botName = "", botId = "";
    private volatile DiscordGateway gateway;
    private final DiscordListen listen;

    public DiscordService(Path root, IncidentService incidents, DiscordSettings settings, Host host, Consumer<String> log, Consumer<String> info) {
        this.root = root;
        this.incidents = incidents;
        this.host = host;
        this.log = log;
        this.info = info;
        this.listen = new DiscordListen(incidents, new DiscordListen.Host() {
            @Override
            public List<IncidentView> views() {
                return host.views();
            }

            @Override
            public String incidentLink(String id) {
                return host.incidentLink(id);
            }

            @Override
            public JsonObject liveStatus() {
                return host.liveStatus();
            }

            @Override
            public void incidentChanged(String id) {
                touch(id);
            }

            @Override
            public void analysisChanged() {
                host.analysisChanged();
            }

            @Override
            public String playerReport(String name, String uuid, String text) {
                return host.playerReport(name, uuid, text);
            }

            @Override
            public String askForLog(String id, String by) {
                return host.askForLog(id, by);
            }
        }, () -> bot, () -> settings, new SdLinkAccounts(gameDirOf(host, root)), log);
        loadState();
        apply(settings);
        exec.scheduleWithFixedDelay(this::digestTick, 2, 5, TimeUnit.MINUTES);
    }

    /**
     * New settings (from the panel or at start). Recreates the bot when the token or limit changed.
     */
    public synchronized void apply(DiscordSettings s) {
        DiscordSettings old = settings;
        settings = s.copy();
        if (old == null || !old.botToken.equals(s.botToken) || old.maxPerMinute != s.maxPerMinute) {
            DiscordBot b = bot;
            if (b != null) b.close();
            bot = DiscordBot.create(s.botToken, s.maxPerMinute, m -> log.accept(m));
            botName = "";
            botId = "";
            DiscordBot nb = bot;
            if (nb != null) nb.me().thenAccept(r -> {
                if (r.ok() && r.body() != null && r.body().has("username")) {
                    botName = r.body().get("username").getAsString();
                    botId = r.id() == null ? "" : r.id();
                }
            });
        }
        boolean wantGateway = bot != null && s.listen;
        boolean gatewayChange = old == null || !old.botToken.equals(s.botToken) || old.listen != s.listen || old.tickets != s.tickets || old.commands != s.commands;
        if (gatewayChange || (wantGateway && gateway == null)) {
            var g = gateway;
            if (g != null) g.stop();
            gateway = null;
            if (wantGateway) {
                int intents = DiscordGateway.GUILDS;
                if (s.tickets) intents |= DiscordGateway.GUILD_MESSAGES | DiscordGateway.MESSAGE_CONTENT;
                gateway = new DiscordGateway(s.botToken.strip(), intents, listen::event, log, info);
                gateway.start();
            }
        }
        if (!s.digest.equals("off") && (old == null || old.digest.equals("off")) && lastDigestMs == 0) {
            lastDigestMs = System.currentTimeMillis();
            saveState();
        }
    }

    public DiscordSettings settings() {
        return settings.copy();
    }

    private static Path gameDirOf(Host h, Path root) {
        try {
            Path p = h.gameDir();
            if (p != null) return p;
        } catch (RuntimeException ignored) {
        }
        return root.toAbsolutePath().getParent();
    }

    public void close() {
        exec.shutdown();
        var g = gateway;
        if (g != null) g.stop();
        DiscordBot b = bot;
        if (b != null) b.close();
    }

    public String statusLine() {
        DiscordSettings s = settings;
        DiscordBot b = bot;
        if (b == null) return "Discord: off" + (s.botToken.isEmpty() ? "" : " (the bot token does not look valid)");
        if (s.incidentChannel.isEmpty()) return "Discord: bot set, but no incident channel";
        var g = gateway;
        String live = g == null ? (s.listen ? "" : " Not listening (buttons, commands and tickets are off).") : " Listening: " + g.status() + ".";
        return "Discord: on" + (botName.isEmpty() ? "" : " as " + botName) + ". " + b.statsLine().replaceFirst("^Discord: ", "") + live;
    }

    /**
     * Invite link with exactly the permissions the bot needs (View Channel + Send Messages + Embed Links), once the token was checked.
     */
    public String inviteUrl() {
        // View Channel, Send Messages, Embed Links, Read Message History; and the slash commands
        return DiscordBot.SNOWFLAKE.matcher(botId).matches() ? "https://discord.com/oauth2/authorize?client_id=" + botId + "&scope=bot%20applications.commands&permissions=84992" : null;
    }

    // ---------------------------------------------------------------- incidents

    /**
     * An incident was recorded or changed (call from any thread).
     */
    public void touch(String id) {
        if (!IncidentStore.validId(id)) return;
        long now = System.currentTimeMillis();
        boolean known;
        synchronized (this) {
            known = posts.containsKey(id);
        }
        Long seen = firstSeen.putIfAbsent(id, now);
        if (firstSeen.size() > 2000) firstSeen.clear();
        long due = known ? DEBOUNCE_MS : Math.max(DEBOUNCE_MS, (seen == null ? now : seen) + settings.delaySeconds * 1000L - now);
        ScheduledFuture<?> old = pending.put(id, exec.schedule(() -> {
            pending.remove(id);
            postOrUpdate(id);
        }, due, TimeUnit.MILLISECONDS));
        if (old != null) old.cancel(false);
    }

    public void deleted(String id) {
        Post p;
        synchronized (this) {
            p = posts.remove(id);
        }
        ScheduledFuture<?> f = pending.remove(id);
        if (f != null) f.cancel(false);
        if (p != null) {
            DiscordBot b = bot;
            if (b != null) b.delete(p.channel, p.message);
            saveState();
        }
    }

    private void postOrUpdate(String id) {
        try {
            listen.refreshAnswers(id);
        } catch (RuntimeException ignored) {
        }
        DiscordSettings s = settings;
        DiscordBot b = bot;
        if (b == null || s.incidentChannel.isEmpty()) return;
        JsonObject detail;
        try {
            detail = incidents.detail(id);
        } catch (RuntimeException e) {
            return;
        }   // deleted meanwhile
        JsonObject inc = detail.getAsJsonObject("incident");
        String cat = inc.has("category") ? inc.get("category").getAsString() : "";
        boolean enabled = switch (cat) {
            case "server" -> s.postServerCrashes;
            case "client" -> s.postClientCrashes;
            case "report" -> s.postReports;
            default -> s.postIncidents;
        };
        String channel = cat.equals("report") ? s.reportChannelOrDefault() : s.incidentChannel;
        Post existing;
        synchronized (this) {
            existing = posts.get(id);
        }
        if (!enabled && existing == null) return;
        IncidentView v = IncidentView.parse(id, inc);
        SeverityRater.Rating rating = v == null ? null : new IncidentRating(host.suspects(), host.views(), incidents::analysisRank).rate(v);
        String sev = detail.get("severityOverride") instanceof JsonObject so ? so.get("severity").getAsString() : rating == null ? "medium" : rating.severity();
        String link = host.incidentLink(id);
        if (existing == null) {
            if (!cat.equals("report") && DiscordSettings.rank(sev) < DiscordSettings.rank(s.minSeverity))
                return;   // may still be posted if it rises later; reports always are
            boolean ping = !s.pingRole.isEmpty() && DiscordSettings.rank(sev) >= DiscordSettings.rank(s.pingMinSeverity);
            JsonObject msg = DiscordPosts.incident(detail, rating, sev, link, ping ? s.pingRole : null);
            if (s.buttons && gateway != null) DiscordPosts.addStaffButtons(msg, detail);
            int hash = hashOf(msg);
            b.post(channel, msg).thenAccept(r -> {
                if (!r.ok() || r.id() == null) return;
                synchronized (this) {
                    posts.put(id, new Post(channel, r.id(), hash, ping, System.currentTimeMillis()));
                    while (posts.size() > MAX_POSTS) posts.remove(posts.keySet().iterator().next());
                }
                saveState();
            });
        } else if (s.updatePosts) {
            JsonObject msg = DiscordPosts.incident(detail, rating, sev, link, existing.pinged ? s.pingRole : null);
            if (s.buttons && gateway != null) DiscordPosts.addStaffButtons(msg, detail);
            if (existing.pinged) msg.getAsJsonObject("allowed_mentions").remove("roles");   // an edit never pings again
            int hash = hashOf(msg);
            if (hash == existing.hash) return;
            b.edit(existing.channel, existing.message, msg).thenAccept(r -> {
                synchronized (this) {
                    if (r.ok())
                        posts.put(id, new Post(existing.channel, existing.message, hash, existing.pinged, existing.atMs));
                    else if (r.status() == 404) posts.remove(id);   // deleted in Discord: forget it
                }
                saveState();
            });
        }
    }

    private static int hashOf(JsonObject msg) {
        JsonObject c = msg.deepCopy();
        c.remove("allowed_mentions");
        return c.toString().hashCode();
    }

    // ---------------------------------------------------------------- alerts

    public void chunkAlert(JsonObject peak) {
        alert(DiscordPosts.chunkAlert(peak, host.panelLink()));
    }

    public void modAlert(JsonObject mod) {
        alert(DiscordPosts.modAlert(mod, host.panelLink()));
    }

    public void systemAlert(JsonObject s) {
        alert(DiscordPosts.systemAlert(s, host.panelLink()));
    }

    public void spike(JsonObject s) {
        alert(DiscordPosts.spike(s, host.panelLink()));
    }

    public void logProblems(List<LogWatch.Post> ps) {
        if (!ps.isEmpty())
            alert(DiscordPosts.logProblems(ps, host.panelLink() == null ? null : host.panelLink() + "#alerts"));
    }

    /** A cause that was fixed before is back. */
    public void regression(IncidentService.Regression r) {
        String code = IncidentCode.of(r.incidentId()), link = host.incidentLink(r.incidentId());
        alert(DiscordPosts.simple("Came back after being fixed: " + code,
                "**" + DiscordPosts.safe(r.what(), 200) + "**\nIt was fixed before (worked " + r.count() + "\u00d7, last on "
                        + java.time.LocalDate.ofInstant(java.time.Instant.ofEpochMilli(r.lastUseMs()), java.time.ZoneId.systemDefault()) + "):\n> "
                        + DiscordPosts.safe(r.fixText(), 300) + (link == null ? "" : "\n" + link), 0xF0883E));
    }

    /** The client pack comparison found something new: one post with the new lines (at most 12). */
    public void packChanges(String packName, List<String> lines) {
        if (lines.isEmpty()) return;
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < Math.min(12, lines.size()); i++) b.append("\u2022 ").append(DiscordPosts.safe(lines.get(i), 180)).append('\n');
        if (lines.size() > 12) b.append("+").append(lines.size() - 12).append(" more in the panel (Mods tab)");
        String link = host.panelLink();
        alert(DiscordPosts.simple("Client pack check: " + lines.size() + " new " + (lines.size() == 1 ? "item" : "items") + (packName == null || packName.isBlank() ? "" : " for " + DiscordPosts.safe(packName, 80)),
                b + (link == null ? "" : "\nPanel: " + link + "#mods"), 0xD29922));
    }

    /** The server keeps crashing right after starting: one urgent post instead of one per crash. */
    public void crashLoop(String incidentId, String cause) {
        String code = IncidentCode.of(incidentId);
        alert(DiscordPosts.simple("Crash loop: the server keeps crashing right after it starts",
                "The last 3 starts all crashed within 10 minutes. Newest: **" + code + "**." + (cause == null || cause.isBlank() ? "" : "\nProbable cause: " + DiscordPosts.safe(cause, 400))
                        + "\nIt will keep crashing until this is fixed; a restart alone will not help.", 0xF85149));
    }

    public void watchHit(WatchWords.Hit h) {
        alert(DiscordPosts.watchHit(h, host.incidentLink(h.incident())));
    }

    private void alert(JsonObject msg) {
        DiscordSettings s = settings;
        DiscordBot b = bot;
        if (b == null || !s.postAlerts || s.alertChannelOrDefault().isEmpty()) return;
        b.post(s.alertChannelOrDefault(), msg);
    }

    // ---------------------------------------------------------------- digest

    private void digestTick() {
        try {
            DiscordSettings s = settings;
            DiscordBot b = bot;
            if (b == null || s.digest.equals("off") || s.digestChannelOrDefault().isEmpty()) return;
            ZonedDateTime now = ZonedDateTime.now(ZoneOffset.UTC);
            ZonedDateTime slot = now.withHour(s.digestHourUtc).withMinute(0).withSecond(0).withNano(0);
            if (s.digest.equals("weekly")) {
                DayOfWeek want = DayOfWeek.valueOf(s.digestWeekday.toUpperCase());
                while (slot.getDayOfWeek() != want || slot.isAfter(now)) slot = slot.minusDays(1);
            } else if (slot.isAfter(now)) slot = slot.minusDays(1);
            long slotMs = slot.toInstant().toEpochMilli();
            synchronized (this) {
                if (lastDigestMs >= slotMs) return;
                lastDigestMs = System.currentTimeMillis();
            }
            saveState();
            b.post(s.digestChannelOrDefault(), DiscordPosts.digest(host.digest(s.digest.equals("weekly") ? 7 : 1), host.panelLink()));
        } catch (RuntimeException e) {
            log.accept("Discord digest skipped: " + e.getClass().getSimpleName());
        }
    }

    // ---------------------------------------------------------------- test and send-now (commands)

    /**
     * Checks the token and every channel, and posts a test message to each. Blocks up to ~15 s: never call it on the server thread.
     */
    public JsonObject test() {
        JsonObject o = new JsonObject();
        DiscordSettings s = settings;
        DiscordBot b = bot;
        JsonArray lines = new JsonArray();
        if (b == null) {
            lines.add(s.botToken.isEmpty() ? "No bot token set." : "The bot token does not look valid.");
            o.add("lines", lines);
            o.addProperty("ok", false);
            return o;
        }
        boolean ok = true;
        try {
            DiscordBot.Result me = b.me().get(15, TimeUnit.SECONDS);
            if (me.ok() && me.body() != null) {
                botName = me.body().get("username").getAsString();
                botId = me.id() == null ? "" : me.id();
                lines.add("Token OK: the bot is " + botName + ".");
            } else {
                lines.add("Token check failed: " + me.error());
                o.add("lines", lines);
                o.addProperty("ok", false);
                return o;
            }
            Map<String, String> chans = new LinkedHashMap<>();
            if (!s.incidentChannel.isEmpty()) chans.merge(s.incidentChannel, "incidents", (a, c) -> a + ", " + c);
            if (!s.alertChannelOrDefault().isEmpty())
                chans.merge(s.alertChannelOrDefault(), "alerts", (a, c) -> a + ", " + c);
            if (!s.digest.equals("off") && !s.digestChannelOrDefault().isEmpty())
                chans.merge(s.digestChannelOrDefault(), "the digest", (a, c) -> a + ", " + c);
            if (chans.isEmpty()) {
                lines.add("No channel set: add at least the incident channel id.");
                ok = false;
            }
            for (var e : chans.entrySet()) {
                DiscordBot.Result r = b.post(e.getKey(), DiscordPosts.test(e.getValue(), host.panelLink())).get(15, TimeUnit.SECONDS);
                if (r.ok()) {
                    DiscordBot.Result c = b.channel(e.getKey()).get(15, TimeUnit.SECONDS);
                    String name = c.ok() && c.body() != null && c.body().has("name") ? "#" + c.body().get("name").getAsString() : e.getKey();
                    lines.add("Channel " + name + " (" + e.getValue() + "): test message sent.");
                } else {
                    lines.add("Channel " + e.getKey() + " (" + e.getValue() + "): " + r.error());
                    ok = false;
                }
            }
        } catch (Exception e) {
            lines.add("Discord did not answer in time.");
            ok = false;
        }
        o.add("lines", lines);
        o.addProperty("ok", ok);
        return o;
    }

    /**
     * Posts the summary of the last `days` days to the summary channel now. False if the bot or channel is missing.
     */
    public boolean sendDigest(int days) {
        DiscordSettings s = settings;
        DiscordBot b = bot;
        if (b == null || s.digestChannelOrDefault().isEmpty()) return false;
        b.post(s.digestChannelOrDefault(), DiscordPosts.digest(host.digest(days == 1 ? 1 : 7), host.panelLink()));
        return true;
    }

    /**
     * Posts the bug report button message (title, text and button label from the settings) to its channel, or edits the
     * one posted before when it is still in the same channel. Blocks up to ~15 s: never on the server thread.
     *
     * @return what happened, for the panel
     */
    public String postReportButton() {
        DiscordSettings s = settings;
        DiscordBot b = bot;
        if (b == null) throw new Refused("The bot is not set up (Settings, Discord: bot token).");
        if (s.reportButtonChannel.isEmpty())
            throw new Refused("Set the channel for the button message first, and save.");
        if (!s.listen)
            throw new Refused("The button needs the live connection: switch on \"Keep a live connection to Discord\" first.");
        JsonObject msg = DiscordPosts.reportButton(s.reportButtonTitle, s.reportButtonText, s.reportButtonLabel);
        String oldCh, oldMsg;
        synchronized (this) {
            oldCh = buttonChannel;
            oldMsg = buttonMessage;
        }
        try {
            if (oldCh.equals(s.reportButtonChannel) && !oldMsg.isEmpty()) {
                DiscordBot.Result r = b.edit(oldCh, oldMsg, msg).get(15, TimeUnit.SECONDS);
                if (r.ok()) return "The button message was updated.";
                if (r.status() != 404) throw new Refused("Discord refused the change: " + r.error());
            }
            DiscordBot.Result r = b.post(s.reportButtonChannel, msg).get(15, TimeUnit.SECONDS);
            if (!r.ok() || r.id() == null)
                throw new Refused("Discord refused the message: " + r.error() + ". Check the channel id and that the bot may write there.");
            if (!oldCh.isEmpty() && !oldMsg.isEmpty() && !oldCh.equals(s.reportButtonChannel))
                b.delete(oldCh, oldMsg);   // moved to another channel
            synchronized (this) {
                buttonChannel = s.reportButtonChannel;
                buttonMessage = r.id();
            }
            saveState();
            return "The button message was posted.";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new Refused("Interrupted.");
        } catch (ExecutionException | TimeoutException e) {
            throw new Refused("Discord did not answer in time.");
        }
    }

    /**
     * Where the button message is, for the panel: {channel, message} or null.
     */
    public synchronized JsonObject reportButtonInfo() {
        if (buttonMessage.isEmpty()) return null;
        JsonObject o = new JsonObject();
        o.addProperty("channel", buttonChannel);
        o.addProperty("message", buttonMessage);
        return o;
    }

    // ---------------------------------------------------------------- state file

    private synchronized void loadState() {
        try {
            Path f = root.resolve("discord-state.json");
            if (!Files.isRegularFile(f) || Files.size(f) > 2_000_000) return;
            JsonObject o = JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)).getAsJsonObject();
            lastDigestMs = o.has("lastDigestMs") ? o.get("lastDigestMs").getAsLong() : 0;
            if (o.get("reportButton") instanceof JsonObject rb && rb.has("channel") && rb.has("message")) {
                String ch = rb.get("channel").getAsString(), m = rb.get("message").getAsString();
                if (DiscordBot.SNOWFLAKE.matcher(ch).matches() && DiscordBot.SNOWFLAKE.matcher(m).matches()) {
                    buttonChannel = ch;
                    buttonMessage = m;
                }
            }
            if (o.get("posts") instanceof JsonObject p) for (var e : p.entrySet()) {
                if (posts.size() >= MAX_POSTS || !IncidentStore.validId(e.getKey()) || !(e.getValue() instanceof JsonObject x))
                    continue;
                String ch = x.get("channel").getAsString(), msg = x.get("message").getAsString();
                if (!DiscordBot.SNOWFLAKE.matcher(ch).matches() || !DiscordBot.SNOWFLAKE.matcher(msg).matches())
                    continue;
                posts.put(e.getKey(), new Post(ch, msg, x.get("hash").getAsInt(), x.has("pinged") && x.get("pinged").getAsBoolean(), x.get("atMs").getAsLong()));
            }
        } catch (IOException | RuntimeException e) {
            log.accept("discord-state.json could not be read; old posts will not be edited");
        }
    }

    private void saveState() {
        JsonObject o = new JsonObject();
        synchronized (this) {
            o.addProperty("lastDigestMs", lastDigestMs);
            if (!buttonMessage.isEmpty()) {
                JsonObject rb = new JsonObject();
                rb.addProperty("channel", buttonChannel);
                rb.addProperty("message", buttonMessage);
                o.add("reportButton", rb);
            }
            JsonObject p = new JsonObject();
            posts.forEach((id, x) -> {
                JsonObject j = new JsonObject();
                j.addProperty("channel", x.channel);
                j.addProperty("message", x.message);
                j.addProperty("hash", x.hash);
                j.addProperty("pinged", x.pinged);
                j.addProperty("atMs", x.atMs);
                p.add(id, j);
            });
            o.add("posts", p);
        }
        try {
            SuspectsRunner.writeAtomic(root.resolve("discord-state.json"), o + "\n");
        } catch (IOException ignored) {
        }
    }
}
