package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.DiscordBot;
import com.fjornlabs.crashforensics.core.DiscordSettings;
import com.fjornlabs.crashforensics.core.IncidentView;
import com.fjornlabs.crashforensics.core.SeverityRater;
import com.fjornlabs.crashforensics.core.SuspectsRunner;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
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
 * No Minecraft classes.
 */
public final class DiscordService {
    private static final int MAX_POSTS = 1000;
    private static final long DEBOUNCE_MS = 15_000;

    /** What the service needs from the mod. All calls must be thread-safe. */
    public interface Host {
        List<IncidentView> views();
        /** A fresh copy of the suspects report, or null. */
        JsonElement suspects();
        /** Panel link to an incident (no token), or null when no public panel address is set. */
        String incidentLink(String id);
        String panelLink();
        /** One line about server health for the digest, or null. */
        String healthLine();
    }

    private record Post(String channel, String message, int hash, boolean pinged, long atMs) {}

    private final Path root;
    private final IncidentService incidents;
    private final Host host;
    private final Consumer<String> log;
    private final ScheduledExecutorService exec = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "CrashForensics-DiscordPosts");
        t.setDaemon(true);
        return t;
    });
    private final Map<String, ScheduledFuture<?>> pending = new ConcurrentHashMap<>();
    private final Map<String, Long> firstSeen = new ConcurrentHashMap<>();
    private final Map<String, Post> posts = new LinkedHashMap<>();   // guarded by this
    private long lastDigestMs;                                         // guarded by this
    private volatile DiscordSettings settings;
    private volatile DiscordBot bot;
    private volatile String botName = "", botId = "";

    public DiscordService(Path root, IncidentService incidents, DiscordSettings settings, Host host, Consumer<String> log) {
        this.root = root;
        this.incidents = incidents;
        this.host = host;
        this.log = log;
        loadState();
        apply(settings);
        exec.scheduleWithFixedDelay(this::digestTick, 2, 5, TimeUnit.MINUTES);
    }

    /** New settings (from the panel or at start). Recreates the bot when the token or limit changed. */
    public synchronized void apply(DiscordSettings s) {
        DiscordSettings old = settings;
        settings = s.copy();
        if (old == null || !old.botToken.equals(s.botToken) || old.maxPerMinute != s.maxPerMinute) {
            DiscordBot b = bot;
            if (b != null) b.close();
            bot = DiscordBot.create(s.botToken, s.maxPerMinute, m -> log.accept(m));
            botName = ""; botId = "";
            DiscordBot nb = bot;
            if (nb != null) nb.me().thenAccept(r -> { if (r.ok() && r.body() != null && r.body().has("username")) { botName = r.body().get("username").getAsString(); botId = r.id() == null ? "" : r.id(); } });
        }
        if (!s.digest.equals("off") && (old == null || old.digest.equals("off")) && lastDigestMs == 0) { lastDigestMs = System.currentTimeMillis(); saveState(); }
    }

    public DiscordSettings settings() { return settings.copy(); }

    public void close() {
        exec.shutdown();
        DiscordBot b = bot;
        if (b != null) b.close();
    }

    public String statusLine() {
        DiscordSettings s = settings;
        DiscordBot b = bot;
        if (b == null) return "Discord: off" + (s.botToken.isEmpty() ? "" : " (the bot token does not look valid)");
        if (s.incidentChannel.isEmpty()) return "Discord: bot set, but no incident channel";
        return "Discord: on" + (botName.isEmpty() ? "" : " as " + botName) + ". " + b.statsLine().replaceFirst("^Discord: ", "");
    }

    /** Invite link with exactly the permissions the bot needs (View Channel + Send Messages + Embed Links), once the token was checked. */
    public String inviteUrl() {
        return DiscordBot.SNOWFLAKE.matcher(botId).matches() ? "https://discord.com/oauth2/authorize?client_id=" + botId + "&scope=bot&permissions=19456" : null;
    }

    // ---------------------------------------------------------------- incidents

    /** An incident was recorded or changed (call from any thread). */
    public void touch(String id) {
        if (!IncidentStore.validId(id)) return;
        long now = System.currentTimeMillis();
        boolean known;
        synchronized (this) { known = posts.containsKey(id); }
        Long seen = firstSeen.putIfAbsent(id, now);
        if (firstSeen.size() > 2000) firstSeen.clear();
        long due = known ? DEBOUNCE_MS : Math.max(DEBOUNCE_MS, (seen == null ? now : seen) + settings.delaySeconds * 1000L - now);
        ScheduledFuture<?> old = pending.put(id, exec.schedule(() -> { pending.remove(id); postOrUpdate(id); }, due, TimeUnit.MILLISECONDS));
        if (old != null) old.cancel(false);
    }

    public void deleted(String id) {
        Post p;
        synchronized (this) { p = posts.remove(id); }
        ScheduledFuture<?> f = pending.remove(id);
        if (f != null) f.cancel(false);
        if (p != null) { DiscordBot b = bot; if (b != null) b.delete(p.channel, p.message); saveState(); }
    }

    private void postOrUpdate(String id) {
        DiscordSettings s = settings;
        DiscordBot b = bot;
        if (b == null || s.incidentChannel.isEmpty()) return;
        JsonObject detail;
        try { detail = incidents.detail(id); } catch (RuntimeException e) { return; }   // deleted meanwhile
        JsonObject inc = detail.getAsJsonObject("incident");
        String cat = inc.has("category") ? inc.get("category").getAsString() : "";
        boolean enabled = switch (cat) { case "server" -> s.postServerCrashes; case "client" -> s.postClientCrashes; default -> s.postIncidents; };
        Post existing;
        synchronized (this) { existing = posts.get(id); }
        if (!enabled && existing == null) return;
        IncidentView v = IncidentView.parse(id, inc);
        SeverityRater.Rating rating = v == null ? null : new IncidentRating(host.suspects(), host.views(), incidents::analysisRank).rate(v);
        String sev = detail.get("severityOverride") instanceof JsonObject so ? so.get("severity").getAsString() : rating == null ? "medium" : rating.severity();
        String link = host.incidentLink(id);
        if (existing == null) {
            if (DiscordSettings.rank(sev) < DiscordSettings.rank(s.minSeverity)) return;   // may still be posted if it rises later
            boolean ping = !s.pingRole.isEmpty() && DiscordSettings.rank(sev) >= DiscordSettings.rank(s.pingMinSeverity);
            JsonObject msg = DiscordPosts.incident(detail, rating, sev, link, ping ? s.pingRole : null);
            int hash = hashOf(msg);
            b.post(s.incidentChannel, msg).thenAccept(r -> {
                if (!r.ok() || r.id() == null) return;
                synchronized (this) {
                    posts.put(id, new Post(s.incidentChannel, r.id(), hash, ping, System.currentTimeMillis()));
                    while (posts.size() > MAX_POSTS) posts.remove(posts.keySet().iterator().next());
                }
                saveState();
            });
        } else if (s.updatePosts) {
            JsonObject msg = DiscordPosts.incident(detail, rating, sev, link, existing.pinged ? s.pingRole : null);
            if (existing.pinged) msg.getAsJsonObject("allowed_mentions").remove("roles");   // an edit never pings again
            int hash = hashOf(msg);
            if (hash == existing.hash) return;
            b.edit(existing.channel, existing.message, msg).thenAccept(r -> {
                synchronized (this) {
                    if (r.ok()) posts.put(id, new Post(existing.channel, existing.message, hash, existing.pinged, existing.atMs));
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

    public void chunkAlert(JsonObject peak) { alert(DiscordPosts.chunkAlert(peak, host.panelLink())); }

    public void modAlert(JsonObject mod) { alert(DiscordPosts.modAlert(mod, host.panelLink())); }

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
            b.post(s.digestChannelOrDefault(), DiscordPosts.digest(buildDigest(s.digest.equals("weekly") ? 7 : 1), host.panelLink()));
        } catch (RuntimeException e) {
            log.accept("Discord digest skipped: " + e.getClass().getSimpleName());
        }
    }

    /** Also used by /forensics discord digest. */
    public DiscordPosts.Digest buildDigest(int days) {
        long from = System.currentTimeMillis() - days * 86_400_000L;
        int total = 0, server = 0, open = 0, resolved = 0;
        Map<String, Integer> byKind = new LinkedHashMap<>(), players = new LinkedHashMap<>();
        for (IncidentView v : host.views()) {
            if (v.timeMs() < from) continue;
            total++;
            byKind.merge(v.category() == null ? "other" : v.category(), 1, Integer::sum);
            if ("server".equals(v.category())) server++;
            if (v.name() != null && !v.name().isEmpty()) players.merge(v.name(), 1, Integer::sum);
            String st = incidents.status(v.id());
            if (st.equals("resolved") || st.equals("false_positive")) resolved++; else open++;
        }
        List<String> top = players.entrySet().stream().sorted(Map.Entry.<String, Integer>comparingByValue().reversed()).limit(3)
                .map(e -> e.getKey() + " (" + e.getValue() + ")").toList();
        List<String> alerts = new ArrayList<>();
        if (host.suspects() instanceof JsonObject su) {
            if (su.get("chunkPeaks") instanceof JsonArray pk) for (JsonElement e : pk) {
                if (alerts.size() >= 3) break;
                JsonObject p = e.getAsJsonObject();
                alerts.add("Chunk " + p.get("cx").getAsInt() + ", " + p.get("cz").getAsInt() + " (" + p.get("players").getAsInt() + " players)");
            }
            if (su.get("modSuspects") instanceof JsonArray ms) for (JsonElement e : ms) {
                if (alerts.size() >= 5) break;
                alerts.add("Mod " + e.getAsJsonObject().get("mod").getAsString());
            }
        }
        return new DiscordPosts.Digest(days == 7 ? "weekly" : "daily", total, byKind, server, open, resolved, top, alerts, incidents.fixUsesSince(from), host.healthLine());
    }

    // ---------------------------------------------------------------- test and send-now (commands)

    /** Checks the token and every channel, and posts a test message to each. Blocks up to ~15 s: never call it on the server thread. */
    public JsonObject test() {
        JsonObject o = new JsonObject();
        DiscordSettings s = settings;
        DiscordBot b = bot;
        JsonArray lines = new JsonArray();
        if (b == null) { lines.add(s.botToken.isEmpty() ? "No bot token set." : "The bot token does not look valid."); o.add("lines", lines); o.addProperty("ok", false); return o; }
        boolean ok = true;
        try {
            DiscordBot.Result me = b.me().get(15, TimeUnit.SECONDS);
            if (me.ok() && me.body() != null) { botName = me.body().get("username").getAsString(); botId = me.id() == null ? "" : me.id(); lines.add("Token OK: the bot is " + botName + "."); }
            else { lines.add("Token check failed: " + me.error()); o.add("lines", lines); o.addProperty("ok", false); return o; }
            Map<String, String> chans = new LinkedHashMap<>();
            if (!s.incidentChannel.isEmpty()) chans.merge(s.incidentChannel, "incidents", (a, c) -> a + ", " + c);
            if (!s.alertChannelOrDefault().isEmpty()) chans.merge(s.alertChannelOrDefault(), "alerts", (a, c) -> a + ", " + c);
            if (!s.digest.equals("off") && !s.digestChannelOrDefault().isEmpty()) chans.merge(s.digestChannelOrDefault(), "the digest", (a, c) -> a + ", " + c);
            if (chans.isEmpty()) { lines.add("No channel set: add at least the incident channel id."); ok = false; }
            for (var e : chans.entrySet()) {
                DiscordBot.Result r = b.post(e.getKey(), DiscordPosts.test(e.getValue(), host.panelLink())).get(15, TimeUnit.SECONDS);
                if (r.ok()) {
                    DiscordBot.Result c = b.channel(e.getKey()).get(15, TimeUnit.SECONDS);
                    String name = c.ok() && c.body() != null && c.body().has("name") ? "#" + c.body().get("name").getAsString() : e.getKey();
                    lines.add("Channel " + name + " (" + e.getValue() + "): test message sent.");
                } else { lines.add("Channel " + e.getKey() + " (" + e.getValue() + "): " + r.error()); ok = false; }
            }
        } catch (Exception e) {
            lines.add("Discord did not answer in time.");
            ok = false;
        }
        o.add("lines", lines);
        o.addProperty("ok", ok);
        return o;
    }

    public boolean sendDigestNow() {
        DiscordSettings s = settings;
        DiscordBot b = bot;
        if (b == null || s.digestChannelOrDefault().isEmpty()) return false;
        b.post(s.digestChannelOrDefault(), DiscordPosts.digest(buildDigest(s.digest.equals("weekly") ? 7 : 1), host.panelLink()));
        return true;
    }

    // ---------------------------------------------------------------- state file

    private synchronized void loadState() {
        try {
            Path f = root.resolve("discord-state.json");
            if (!Files.isRegularFile(f) || Files.size(f) > 2_000_000) return;
            JsonObject o = JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)).getAsJsonObject();
            lastDigestMs = o.has("lastDigestMs") ? o.get("lastDigestMs").getAsLong() : 0;
            if (o.get("posts") instanceof JsonObject p) for (var e : p.entrySet()) {
                if (posts.size() >= MAX_POSTS || !IncidentStore.validId(e.getKey()) || !(e.getValue() instanceof JsonObject x)) continue;
                String ch = x.get("channel").getAsString(), msg = x.get("message").getAsString();
                if (!DiscordBot.SNOWFLAKE.matcher(ch).matches() || !DiscordBot.SNOWFLAKE.matcher(msg).matches()) continue;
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
            JsonObject p = new JsonObject();
            posts.forEach((id, x) -> {
                JsonObject j = new JsonObject();
                j.addProperty("channel", x.channel); j.addProperty("message", x.message); j.addProperty("hash", x.hash);
                j.addProperty("pinged", x.pinged); j.addProperty("atMs", x.atMs);
                p.add(id, j);
            });
            o.add("posts", p);
        }
        try { SuspectsRunner.writeAtomic(root.resolve("discord-state.json"), o + "\n"); } catch (IOException ignored) { }
    }
}
