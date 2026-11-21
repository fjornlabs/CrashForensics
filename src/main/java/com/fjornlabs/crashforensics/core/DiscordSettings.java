package com.fjornlabs.crashforensics.core;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Discord settings in crash-forensics/discord.json, edited by hand (then /forensics discord reload). The bot token is a
 * secret: it is stored here and never sent back to the panel. Every value is validated; bad values fall back to defaults.
 * Created on first start from the old config.json discord keys (postIncidents / postSuspects). No Minecraft classes.
 */
public final class DiscordSettings {
    public static final String FILE = "discord.json";
    public static final List<String> SEVERITIES = List.of("low", "medium", "high", "critical");
    public static final List<String> DIGESTS = List.of("off", "daily", "weekly");
    public static final List<String> WEEKDAYS = List.of("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday");

    public String botToken = "";
    public String incidentChannel = "";
    public String alertChannel = "";        // empty = incident channel
    public String digestChannel = "";       // empty = incident channel
    public boolean postIncidents = true;    // player disconnects recorded as incidents
    public boolean postServerCrashes = true;
    public boolean postClientCrashes = true;
    public boolean postAlerts = true;       // chunk and mod alerts
    public String minSeverity = "medium";   // incidents below this are not posted
    public int delaySeconds = 90;           // wait for logs and analysis before the first post
    public boolean updatePosts = true;      // edit the post when analysis, fixes or status change
    public String pingRole = "";            // role id to mention, empty = never
    public String pingMinSeverity = "critical";
    public String digest = "off";
    public int digestHourUtc = 9;
    public String digestWeekday = "monday";
    public int maxPerMinute = 10;

    public String alertChannelOrDefault() { return alertChannel.isEmpty() ? incidentChannel : alertChannel; }
    public String digestChannelOrDefault() { return digestChannel.isEmpty() ? incidentChannel : digestChannel; }
    public boolean configured() { return DiscordBot.looksLikeToken(botToken) && !incidentChannel.isEmpty(); }

    public static int rank(String sev) { int i = SEVERITIES.indexOf(sev); return i < 0 ? 1 : i; }

    public static DiscordSettings loadOrCreate(Path root, ForensicsConfig legacy, Consumer<String> warn) {
        Path f = root.resolve(FILE);
        DiscordSettings s = new DiscordSettings();
        if (Files.isRegularFile(f)) {
            try {
                if (Files.size(f) > 100_000) throw new IOException("too large");
                s.apply(JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)).getAsJsonObject(), true);
                return s;
            } catch (IOException | RuntimeException e) {
                warn.accept("discord.json could not be read (" + e.getClass().getSimpleName() + "); Discord is off until it is fixed");
                return new DiscordSettings();
            }
        }
        if (legacy != null) {
            s.postIncidents = legacy.discordPostIncidents;
            s.postAlerts = legacy.discordPostSuspects;
            s.maxPerMinute = legacy.discordMaxPerMinute;
            if (legacy.discordWebhookUrl != null && !legacy.discordWebhookUrl.isBlank())
                warn.accept("Discord webhooks are no longer used: set up a bot in crash-forensics/discord.json (the old webhook address in config.json is ignored)");
        }
        try { s.save(root); } catch (IOException e) { warn.accept("could not create discord.json: " + e.getMessage()); }
        return s;
    }

    /** Applies the fields present in o (validated). keepToken = false ignores a botToken in o unless it is non-empty. */
    public void apply(JsonObject o, boolean fromFile) {
        String tok = str(o, "botToken", null);
        if (tok != null && (fromFile || !tok.isBlank())) botToken = DiscordBot.looksLikeToken(tok) || tok.isBlank() ? tok.strip() : botToken;
        incidentChannel = channel(o, "incidentChannel", incidentChannel);
        alertChannel = channel(o, "alertChannel", alertChannel);
        digestChannel = channel(o, "digestChannel", digestChannel);
        pingRole = channel(o, "pingRole", pingRole);
        postIncidents = bool(o, "postIncidents", postIncidents);
        postServerCrashes = bool(o, "postServerCrashes", postServerCrashes);
        postClientCrashes = bool(o, "postClientCrashes", postClientCrashes);
        postAlerts = bool(o, "postAlerts", postAlerts);
        updatePosts = bool(o, "updatePosts", updatePosts);
        minSeverity = pick(o, "minSeverity", SEVERITIES, minSeverity);
        pingMinSeverity = pick(o, "pingMinSeverity", SEVERITIES, pingMinSeverity);
        digest = pick(o, "digest", DIGESTS, digest);
        digestWeekday = pick(o, "digestWeekday", WEEKDAYS, digestWeekday);
        delaySeconds = Math.max(10, Math.min(900, num(o, "delaySeconds", delaySeconds)));
        digestHourUtc = Math.max(0, Math.min(23, num(o, "digestHourUtc", digestHourUtc)));
        maxPerMinute = Math.max(1, Math.min(30, num(o, "maxPerMinute", maxPerMinute)));
    }

    private JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("_about", "Discord bot settings. After editing, run /forensics discord reload (or restart). botToken is a secret (Discord Developer Portal > your app > Bot > Reset Token). Channel and role ids: turn on Developer Mode in Discord, then right-click > Copy ID. minSeverity: low, medium, high or critical. digest: off, daily or weekly.");
        o.addProperty("botToken", botToken);
        o.addProperty("incidentChannel", incidentChannel);
        o.addProperty("alertChannel", alertChannel);
        o.addProperty("digestChannel", digestChannel);
        o.addProperty("postIncidents", postIncidents);
        o.addProperty("postServerCrashes", postServerCrashes);
        o.addProperty("postClientCrashes", postClientCrashes);
        o.addProperty("postAlerts", postAlerts);
        o.addProperty("minSeverity", minSeverity);
        o.addProperty("delaySeconds", delaySeconds);
        o.addProperty("updatePosts", updatePosts);
        o.addProperty("pingRole", pingRole);
        o.addProperty("pingMinSeverity", pingMinSeverity);
        o.addProperty("digest", digest);
        o.addProperty("digestHourUtc", digestHourUtc);
        o.addProperty("digestWeekday", digestWeekday);
        o.addProperty("maxPerMinute", maxPerMinute);
        return o;
    }

    public void save(Path root) throws IOException {
        SuspectsRunner.writeAtomic(root.resolve(FILE), new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(toJson()) + "\n");
    }

    public DiscordSettings copy() {
        DiscordSettings c = new DiscordSettings();
        c.apply(toJson(), true);
        return c;
    }

    private static String str(JsonObject o, String k, String d) { return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : d; }
    private static boolean bool(JsonObject o, String k, boolean d) { try { return o.has(k) ? o.get(k).getAsBoolean() : d; } catch (RuntimeException e) { return d; } }
    private static int num(JsonObject o, String k, int d) { try { return o.has(k) ? o.get(k).getAsInt() : d; } catch (RuntimeException e) { return d; } }
    private static String channel(JsonObject o, String k, String d) {
        String v = str(o, k, null);
        if (v == null) return d;
        v = v.strip();
        return v.isEmpty() || DiscordBot.SNOWFLAKE.matcher(v).matches() ? v : d;
    }
    private static String pick(JsonObject o, String k, List<String> allowed, String d) {
        String v = str(o, k, null);
        if (v == null) return d;
        v = v.strip().toLowerCase(Locale.ROOT);
        return allowed.contains(v) ? v : d;
    }
}
