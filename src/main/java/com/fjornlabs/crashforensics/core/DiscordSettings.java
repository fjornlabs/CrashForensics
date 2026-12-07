package com.fjornlabs.crashforensics.core;

import com.google.gson.*;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

/**
 * Discord settings in crash-forensics/discord.json, edited by hand (then /forensics reload), or in the panel's Settings. The bot token is a
 * secret: it is stored here and never sent back to the panel. Every value is validated; bad values fall back to defaults.
 * Created on first start from the old config.json discord keys (postIncidents / postSuspects).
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
    public String reportChannel = "";       // player bug reports; empty = incident channel
    public boolean postReports = true;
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
    // listening (gateway): tickets, buttons, slash commands
    public boolean listen = true;                       // keep a live connection to Discord (needed for everything below)
    public List<String> staffRoles = new ArrayList<>();   // role ids allowed to use the staff buttons and commands
    public boolean buttons = true;                      // status / fix buttons on incident posts
    public boolean commands = true;                     // /status, /incident, /lastcrash
    public boolean tickets = true;                      // watch ticket channels for incident IDs and players with recent crashes
    public List<String> ticketCategories = new ArrayList<>();   // category ids holding ticket channels
    public String ticketChannelPattern = "ticket.*";   // or channels whose name matches this (regular expression, whole name)
    public boolean ticketSuggest = true;                // suggest an incident when the ticket's author or a named player crashed recently
    public boolean ticketCapture = true;                // store a linked ticket's messages in the incident
    public boolean ticketAttachments = true;            // attach .log / .txt files posted in a linked ticket and analyze them
    public boolean useSdlink = true;                    // use Simple Discord Link's linked accounts when that mod is installed
    // the bug report button message (posted from the panel)
    public String reportButtonChannel = "";
    public String reportButtonTitle = "Found a problem on the server?";
    public String reportButtonText = "Press the button below to send a bug report to the staff. Tell us what happened and where. You get an ID; mention it in a ticket to add pictures.";
    public String reportButtonLabel = "Report a problem";

    public String alertChannelOrDefault() {
        return alertChannel.isEmpty() ? incidentChannel : alertChannel;
    }

    public String reportChannelOrDefault() {
        return reportChannel.isEmpty() ? incidentChannel : reportChannel;
    }

    public String digestChannelOrDefault() {
        return digestChannel.isEmpty() ? incidentChannel : digestChannel;
    }

    public boolean configured() {
        return DiscordBot.looksLikeToken(botToken) && !incidentChannel.isEmpty();
    }

    public static int rank(String sev) {
        int i = SEVERITIES.indexOf(sev);
        return i < 0 ? 1 : i;
    }

    public static DiscordSettings loadOrCreate(Path root, ForensicsConfig cfg, Consumer<String> warn) {
        Path f = root.resolve(FILE);
        DiscordSettings s = new DiscordSettings();
        SuspectsRunner.ownerOnly(f);   // holds the bot token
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
        if (cfg != null) s.maxPerMinute = cfg.discordMaxPerMinute;
        try {
            s.save(root);
        } catch (IOException e) {
            warn.accept("could not create discord.json: " + e.getMessage());
        }
        return s;
    }

    /**
     * Applies the fields present in o (validated). keepToken = false ignores a botToken in o unless it is non-empty.
     */
    public void apply(JsonObject o, boolean fromFile) {
        String tok = str(o, "botToken", null);
        if (tok != null && (fromFile || !tok.isBlank()))
            botToken = DiscordBot.looksLikeToken(tok) || tok.isBlank() ? tok.strip() : botToken;
        incidentChannel = channel(o, "incidentChannel", incidentChannel);
        alertChannel = channel(o, "alertChannel", alertChannel);
        digestChannel = channel(o, "digestChannel", digestChannel);
        reportChannel = channel(o, "reportChannel", reportChannel);
        postReports = bool(o, "postReports", postReports);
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
        listen = bool(o, "listen", listen);
        buttons = bool(o, "buttons", buttons);
        commands = bool(o, "commands", commands);
        tickets = bool(o, "tickets", tickets);
        ticketSuggest = bool(o, "ticketSuggest", ticketSuggest);
        ticketCapture = bool(o, "ticketCapture", ticketCapture);
        ticketAttachments = bool(o, "ticketAttachments", ticketAttachments);
        useSdlink = bool(o, "useSdlink", useSdlink);
        staffRoles = ids(o, "staffRoles", staffRoles);
        ticketCategories = ids(o, "ticketCategories", ticketCategories);
        reportButtonChannel = channel(o, "reportButtonChannel", reportButtonChannel);
        reportButtonTitle = text(o, "reportButtonTitle", reportButtonTitle, 256);
        reportButtonText = text(o, "reportButtonText", reportButtonText, 2000);
        reportButtonLabel = text(o, "reportButtonLabel", reportButtonLabel, 80);
        String pat = str(o, "ticketChannelPattern", null);
        if (pat != null) {
            pat = pat.strip();
            try {
                if (pat.length() <= 200) {
                    Pattern.compile(pat);
                    ticketChannelPattern = pat;
                }
            } catch (PatternSyntaxException ignored) {
            }
        }
    }

    /**
     * A list of Discord ids, as a JSON array or a comma/space separated text; bad entries dropped, at most 25.
     */
    private static List<String> ids(JsonObject o, String k, List<String> d) {
        if (!o.has(k)) return d;
        List<String> raw = new ArrayList<>();
        JsonElement e = o.get(k);
        if (e.isJsonArray()) for (JsonElement x : e.getAsJsonArray()) {
            if (x.isJsonPrimitive()) raw.add(x.getAsString());
        }
        else if (e.isJsonPrimitive()) for (String s : e.getAsString().split("[,\\s]+")) raw.add(s);
        List<String> out = new ArrayList<>();
        for (String s : raw) {
            s = s.strip();
            if (DiscordBot.SNOWFLAKE.matcher(s).matches() && !out.contains(s) && out.size() < 25) out.add(s);
        }
        return out;
    }

    private JsonObject toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("_about", "Discord bot settings. After editing, run /forensics reload (or change it in the panel's Settings). botToken is a secret (Discord Developer Portal > your app > Bot > Reset Token). Channel and role ids: turn on Developer Mode in Discord, then right-click > Copy ID. minSeverity: low, medium, high or critical. digest: off, daily or weekly. listen = keep a live connection (needed for buttons, /commands and tickets; reading ticket messages also needs the Message Content intent switched on in the Developer Portal). staffRoles = role ids that may use the staff buttons and commands. Tickets: channels in ticketCategories or whose name matches ticketChannelPattern are watched for incident IDs (CF-XXXXXX) and players with recent crashes; nothing is ever posted in other channels.");
        o.addProperty("botToken", botToken);
        o.addProperty("incidentChannel", incidentChannel);
        o.addProperty("alertChannel", alertChannel);
        o.addProperty("digestChannel", digestChannel);
        o.addProperty("reportChannel", reportChannel);
        o.addProperty("postReports", postReports);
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
        o.addProperty("listen", listen);
        JsonArray sr = new JsonArray();
        staffRoles.forEach(sr::add);
        o.add("staffRoles", sr);
        o.addProperty("buttons", buttons);
        o.addProperty("commands", commands);
        o.addProperty("tickets", tickets);
        JsonArray tc = new JsonArray();
        ticketCategories.forEach(tc::add);
        o.add("ticketCategories", tc);
        o.addProperty("ticketChannelPattern", ticketChannelPattern);
        o.addProperty("ticketSuggest", ticketSuggest);
        o.addProperty("ticketCapture", ticketCapture);
        o.addProperty("ticketAttachments", ticketAttachments);
        o.addProperty("useSdlink", useSdlink);
        o.addProperty("reportButtonChannel", reportButtonChannel);
        o.addProperty("reportButtonTitle", reportButtonTitle);
        o.addProperty("reportButtonText", reportButtonText);
        o.addProperty("reportButtonLabel", reportButtonLabel);
        return o;
    }

    /**
     * For the panel's Settings tab: every setting except the token (only whether one is set).
     */
    public JsonObject panelJson() {
        JsonObject o = toJson();
        o.remove("_about");
        o.remove("botToken");
        o.addProperty("tokenSet", DiscordBot.looksLikeToken(botToken));
        return o;
    }

    /**
     * A panel edit: the same validation as the file, but bad values are refused with a message instead of being ignored.
     * botToken: only replaced when a new one is given; removeToken = true clears it.
     */
    public void applyPanel(JsonObject in) {
        for (String k : new String[]{"incidentChannel", "alertChannel", "digestChannel", "reportChannel", "pingRole", "reportButtonChannel"}) {
            String v = str(in, k, null);
            if (v != null && !v.isBlank() && !DiscordBot.SNOWFLAKE.matcher(v.strip()).matches())
                throw new IllegalArgumentException(k + " must be a Discord id (a long number: turn on Developer Mode, right-click, Copy ID).");
        }
        String tok = str(in, "botToken", null);
        if (tok != null && !tok.isBlank() && !DiscordBot.looksLikeToken(tok.strip()))
            throw new IllegalArgumentException("That does not look like a bot token. Copy it again from the Discord Developer Portal (Bot > Reset Token).");
        for (String k : new String[]{"minSeverity", "pingMinSeverity"}) {
            String v = str(in, k, null);
            if (v != null && !SEVERITIES.contains(v)) throw new IllegalArgumentException(k + ": pick a severity.");
        }
        String dg = str(in, "digest", null);
        if (dg != null && !DIGESTS.contains(dg)) throw new IllegalArgumentException("digest: off, daily or weekly.");
        String wd = str(in, "digestWeekday", null);
        if (wd != null && !WEEKDAYS.contains(wd)) throw new IllegalArgumentException("digestWeekday: pick a day.");
        for (String k : new String[]{"staffRoles", "ticketCategories"}) {
            if (!in.has(k)) continue;
            JsonElement e = in.get(k);
            String all = e.isJsonArray() ? e.toString() : e.isJsonPrimitive() ? e.getAsString() : "";
            for (String s : all.replaceAll("[\\[\\]\"]", " ").split("[,\\s]+"))
                if (!s.isBlank() && !DiscordBot.SNOWFLAKE.matcher(s.strip()).matches())
                    throw new IllegalArgumentException(k + ": \"" + s.strip() + "\" is not a Discord id.");
        }
        for (String[] k : new String[][]{{"reportButtonTitle", "256"}, {"reportButtonText", "2000"}, {"reportButtonLabel", "80"}}) {
            String v = str(in, k[0], null);
            if (v != null && v.strip().length() > Integer.parseInt(k[1]))
                throw new IllegalArgumentException(k[0] + ": at most " + k[1] + " characters.");
            if (v != null && v.isBlank() && !k[0].equals("reportButtonText"))
                throw new IllegalArgumentException(k[0] + " cannot be empty.");
        }
        String pat = str(in, "ticketChannelPattern", null);
        if (pat != null) {
            if (pat.strip().length() > 200)
                throw new IllegalArgumentException("ticketChannelPattern: at most 200 characters.");
            try {
                Pattern.compile(pat.strip());
            } catch (PatternSyntaxException e) {
                throw new IllegalArgumentException("ticketChannelPattern is not a valid pattern: " + e.getDescription());
            }
        }
        JsonObject o = in.deepCopy();
        if (tok == null || tok.isBlank()) o.remove("botToken");
        apply(o, false);
        if (in.has("removeToken") && bool(in, "removeToken", false)) botToken = "";
    }

    public void save(Path root) throws IOException {
        SuspectsRunner.writePrivate(root.resolve(FILE), new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(toJson()) + "\n");
    }

    public DiscordSettings copy() {
        DiscordSettings c = new DiscordSettings();
        c.apply(toJson(), true);
        return c;
    }

    private static String str(JsonObject o, String k, String d) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : d;
    }

    private static boolean bool(JsonObject o, String k, boolean d) {
        try {
            return o.has(k) ? o.get(k).getAsBoolean() : d;
        } catch (RuntimeException e) {
            return d;
        }
    }

    private static int num(JsonObject o, String k, int d) {
        try {
            return o.has(k) ? o.get(k).getAsInt() : d;
        } catch (RuntimeException e) {
            return d;
        }
    }

    /**
     * Free text (control characters except new lines removed); empty or too long keeps the old value (except reportButtonText, which may be empty).
     */
    private static String text(JsonObject o, String k, String d, int max) {
        String v = str(o, k, null);
        if (v == null) return d;
        v = v.replaceAll("[\\p{Cntrl}&&[^\\n]]", "").strip();
        if (v.length() > max || (v.isEmpty() && !k.equals("reportButtonText"))) return d;
        return v;
    }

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
