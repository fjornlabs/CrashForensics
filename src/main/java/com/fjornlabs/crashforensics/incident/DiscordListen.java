package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.*;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.math.BigInteger;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * What the bot does with what it hears over the gateway. Runs on the gateway's event thread.
 * <ul>
 *   <li>Ticket channels (in the configured categories, or named like ticketChannelPattern): an incident ID (CF-XXXXXX) in a
 *       message, or in a ticket bot's embed, links the ticket to that incident and the bot answers with what players may see.
 *       Without an ID, if the ticket's author (via Simple Discord Link) or a player named in it crashed in the last two days,
 *       the bot suggests the incident once, and staff link it with a button. It never opens tickets or writes anywhere else.</li>
 *   <li>A linked ticket's messages are kept with the incident (text redacted, bounded), and .log / .txt files posted in it
 *       are attached and analyzed. Closing (deleting) the channel marks the ticket closed.</li>
 *   <li>Staff buttons on incident posts and slash commands. Only members with a staff role (or Administrator) may change
 *       anything; every change is recorded with their Discord name.</li>
 * </ul>
 * All of it is untrusted input: sizes are capped, text is redacted, and per-channel limits stop floods.
 */
public final class DiscordListen {
    private static final long ADMINISTRATOR = 1L << 3;
    private static final long SUGGEST_WINDOW_MS = 48 * 3_600_000L, MAX_FILE = 8 * 1024 * 1024;
    private static final int MAX_CHANNELS = 5000, MAX_TEXT = 2000;
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_]{3,16}");

    /**
     * What the listener needs from the mod. Thread-safe.
     */
    public interface Host {
        List<IncidentView> views();

        String incidentLink(String id);

        /**
         * TPS, players online, running since, last server crash; for /status.
         */
        JsonObject liveStatus();

        void incidentChanged(String id);

        void analysisChanged();

        /**
         * A bug report sent with the Discord form (no position: the player may not be online). Returns the incident's folder name.
         */
        /** Staff ask the incident's player for their log (the "Ask for their log" button). Returns a message. */
        default String askForLog(String id, String by) {
            throw new Refused("Not available.");
        }

        default String playerReport(String name, String uuid, String text) {
            throw new Refused("Bug reports are not available.");
        }
    }

    private record Chan(String guild, String name, String parent, int type) {
    }

    private final IncidentService incidents;
    private final Host host;
    private final Supplier<DiscordBot> bot;
    private final Supplier<DiscordSettings> settings;
    private final SdLinkAccounts sdlink;
    private final Consumer<String> log;
    private final Map<String, Chan> channels = new HashMap<>();
    private final Map<String, List<String>> linked = new HashMap<>();          // ticket channel -> incident ids
    private final Map<String, Long> suggested = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> e) {
            return size() > 2000;
        }
    };
    private final Map<String, int[]> perChannelMinute = new HashMap<>();        // [minute, count] flood limit
    private volatile String applicationId = "", botUserId = "";
    private final Map<String, Long> notedNonTicket = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Long> e) {
            return size() > 500;
        }
    };
    private boolean indexLoaded;

    public DiscordListen(IncidentService incidents, Host host, Supplier<DiscordBot> bot, Supplier<DiscordSettings> settings, SdLinkAccounts sdlink, Consumer<String> log) {
        this.incidents = incidents;
        this.host = host;
        this.bot = bot;
        this.settings = settings;
        this.sdlink = sdlink;
        this.log = log;
    }

    public String applicationId() {
        return applicationId;
    }

    /**
     * One gateway event (on the gateway's event thread).
     */
    public void event(String type, JsonObject d) {
        switch (type) {
            case "READY" -> {
                if (d.get("application") instanceof JsonObject a && a.has("id"))
                    applicationId = a.get("id").getAsString();
                if (d.get("user") instanceof JsonObject u && u.has("id")) botUserId = u.get("id").getAsString();
                if (!indexLoaded) {
                    indexLoaded = true;
                    try {
                        linked.putAll(incidents.ticketIndex());
                    } catch (RuntimeException ignored) {
                    }
                }
            }
            case "GUILD_CREATE" -> guild(d);
            case "CHANNEL_CREATE", "CHANNEL_UPDATE", "THREAD_CREATE", "THREAD_UPDATE" ->
                    rememberChannel(d, str(d, "guild_id"));
            case "CHANNEL_DELETE", "THREAD_DELETE" -> channelGone(str(d, "id"));
            case "MESSAGE_CREATE" -> message(d);
            case "INTERACTION_CREATE" -> interaction(d);
            default -> {
            }
        }
    }

    // ---------------------------------------------------------------- channels and commands

    private void guild(JsonObject d) {
        String g = str(d, "id");
        for (String k : new String[]{"channels", "threads"})
            if (d.get(k) instanceof JsonArray a)
                for (JsonElement e : a) if (e instanceof JsonObject c) rememberChannel(c, g);
        DiscordSettings s = settings.get();
        DiscordBot b = bot.get();
        if (s.commands && b != null && !applicationId.isEmpty() && DiscordBot.SNOWFLAKE.matcher(g).matches())
            b.setGuildCommands(applicationId, g, commandDefinitions()).thenAccept(r -> {
                if (!r.ok())
                    log.accept("Discord: could not register the slash commands (" + r.error() + "); re-invite the bot with the invite link in Settings");
            });
    }

    private void rememberChannel(JsonObject c, String guild) {
        String id = str(c, "id");
        if (!DiscordBot.SNOWFLAKE.matcher(id).matches()) return;
        if (channels.size() >= MAX_CHANNELS && !channels.containsKey(id)) return;
        channels.put(id, new Chan(guild.isEmpty() ? str(c, "guild_id") : guild, str(c, "name"), str(c, "parent_id"), c.has("type") ? c.get("type").getAsInt() : 0));
    }

    private void channelGone(String id) {
        channels.remove(id);
        List<String> ids = linked.remove(id);
        if (ids != null) for (String inc : ids) {
            try {
                incidents.closeTicket(inc, id);
                host.incidentChanged(inc);
            } catch (RuntimeException ignored) {
            }
        }
    }

    /**
     * A ticket channel: in a ticket category, or named like a ticket (threads count by their parent channel too).
     */
    boolean isTicket(String channelId) {
        DiscordSettings s = settings.get();
        Chan c = channels.get(channelId);
        if (c == null) return false;
        if (!c.parent.isEmpty() && s.ticketCategories.contains(c.parent)) return true;
        Chan parent = channels.get(c.parent);
        if (parent != null && (c.type == 11 || c.type == 12) && !parent.parent.isEmpty() && s.ticketCategories.contains(parent.parent))
            return true;
        try {
            Pattern p = Pattern.compile(s.ticketChannelPattern, Pattern.CASE_INSENSITIVE);
            return !c.name.isEmpty() && SafeRegex.matches(p, c.name);
        } catch (RuntimeException e) {
            return false;
        }
    }

    static JsonArray commandDefinitions() {
        JsonArray a = new JsonArray();
        a.add(command("status", "How the Minecraft server is doing right now", null));
        JsonObject code = option(3, "id", "The incident ID, like CF-7K3Q9A", true);
        a.add(command("incident", "Show a recorded incident by its incident ID", code));
        JsonObject player = option(3, "player", "Minecraft name (staff only; leave empty for your own linked account)", false);
        a.add(command("lastcrash", "The last recorded crash of a player", player));
        a.add(command("knownissues", "Known problems on the server and what fixes them", null));
        return a;
    }

    private static JsonObject command(String name, String description, JsonObject option) {
        JsonObject c = new JsonObject();
        c.addProperty("name", name);
        c.addProperty("description", description);
        c.addProperty("type", 1);
        c.addProperty("dm_permission", false);
        JsonArray opts = new JsonArray();
        if (option != null) opts.add(option);
        c.add("options", opts);
        return c;
    }

    private static JsonObject option(int type, String name, String description, boolean required) {
        JsonObject o = new JsonObject();
        o.addProperty("type", type);
        o.addProperty("name", name);
        o.addProperty("description", description);
        o.addProperty("required", required);
        if (type == 3) o.addProperty("max_length", 40);
        return o;
    }

    // ---------------------------------------------------------------- ticket messages

    private void message(JsonObject m) {
        DiscordSettings s = settings.get();
        DiscordBot b = bot.get();
        String channel = str(m, "channel_id"), guild = str(m, "guild_id");
        if (b == null || !s.tickets || guild.isEmpty()) return;
        if (!isTicket(channel)) {
            // say once per channel and hour why an incident ID there is ignored, so staff can fix the settings
            if (!IncidentCode.find(messageText(m), 1).isEmpty() && notedNonTicket.getOrDefault(channel, 0L) < System.currentTimeMillis() - 3_600_000L) {
                notedNonTicket.put(channel, System.currentTimeMillis());
                Chan c = channels.get(channel);
                log.accept("Discord: an incident ID was posted in #" + (c == null ? channel : Redactor.clean(c.name, 60)) + ", which is not a ticket channel (not in a ticket category and its name does not match the ticket pattern), so it was ignored"
                        + (str(m, "content").isEmpty() && messageText(m).isBlank() ? "" : ""));
            }
            return;
        }
        JsonObject author = m.get("author") instanceof JsonObject a ? a : new JsonObject();
        if (str(author, "id").equals(botUserId)) return;                                  // our own answers
        boolean isBot = author.has("bot") && author.get("bot").getAsBoolean();
        if (!flood(channel)) return;
        String text = messageText(m);
        List<String> ids = linked.getOrDefault(channel, List.of());
        if (!ids.isEmpty() && s.ticketCapture) for (String id : List.copyOf(ids)) capture(id, channel, m, isBot);
        if (!ids.isEmpty() && s.ticketAttachments && !isBot) attachments(stillLinked(ids, channel), m, author);

        // incident IDs: link and answer
        for (String code : IncidentCode.find(text, 3)) {
            String id = IncidentService.findByCode(code, host.views());
            if (id == null) {
                if (!isBot)
                    b.post(channel, DiscordPosts.simple("Unknown incident ID " + code, "No recorded incident has this ID. Check it for typos; very old incidents may have been removed.", 0x8B949E));
                continue;
            }
            if (ids.contains(id)) continue;
            link(id, guild, channel, (isBot ? "ticket bot" : "Discord: " + userName(author)) + " (incident ID in the ticket)", true);
        }
        // nothing linked yet: maybe suggest one, once per channel
        if (linked.getOrDefault(channel, List.of()).isEmpty() && s.ticketSuggest && !suggested.containsKey(channel))
            suggest(channel, m, text, author, isBot);
    }

    private boolean flood(String channel) {
        long minute = System.currentTimeMillis() / 60_000;
        int[] c = perChannelMinute.computeIfAbsent(channel, k -> new int[]{(int) minute, 0});
        if (c[0] != (int) minute) {
            c[0] = (int) minute;
            c[1] = 0;
        }
        if (perChannelMinute.size() > 2000) perChannelMinute.clear();
        return ++c[1] <= 30;
    }

    /**
     * The message text plus the text of its embeds (ticket bots put the opening form there).
     */
    static String messageText(JsonObject m) {
        StringBuilder b = new StringBuilder(str(m, "content"));
        if (m.get("embeds") instanceof JsonArray es) for (JsonElement e : es) {
            if (!(e instanceof JsonObject eo)) continue;
            b.append('\n').append(str(eo, "title")).append('\n').append(str(eo, "description"));
            if (eo.get("fields") instanceof JsonArray fs) for (JsonElement f : fs)
                if (f instanceof JsonObject fo)
                    b.append('\n').append(str(fo, "name")).append(": ").append(str(fo, "value"));
            if (b.length() > 8000) break;
        }
        return b.length() > 8000 ? b.substring(0, 8000) : b.toString();
    }

    private void link(String id, String guild, String channel, String by, boolean answer) {
        DiscordBot b = bot.get();
        Chan c = channels.get(channel);
        try {
            boolean added = incidents.linkTicket(id, guild, channel, c == null ? channel : c.name, by, new JsonArray());
            if (!added) return;
        } catch (Refused e) {
            return;
        }
        linked.computeIfAbsent(channel, k -> new ArrayList<>()).add(id);
        if (linked.size() > 5000) linked.clear();
        log.accept("Discord ticket #" + (c == null ? channel : Redactor.clean(c.name, 60)) + " linked to incident " + id + " by " + by);
        AuditLog.note(by, "discord", "ticket-link", IncidentCode.of(id), "#" + (c == null ? channel : Redactor.clean(c.name, 60)));
        if (answer && b != null) {
            try {
                b.post(channel, answerFor(id)).thenAccept(r -> {
                    if (r.ok() && r.id() != null) incidents.setTicketAnswer(id, channel, r.id());
                });
            } catch (RuntimeException ignored) {
            }
        }
        // the conversation so far: the last 50 messages, oldest first
        if (b != null && settings.get().ticketCapture) b.recentMessages(channel, 50).thenAccept(arr -> {
            for (int i = arr.size() - 1; i >= 0; i--)
                if (arr.get(i) instanceof JsonObject m) {
                    JsonObject a = m.get("author") instanceof JsonObject x ? x : new JsonObject();
                    if (str(a, "id").equals(botUserId)) continue;
                    capture(id, channel, m, a.has("bot") && a.get("bot").getAsBoolean());
                }
            host.incidentChanged(id);
        });
        host.incidentChanged(id);
    }

    /**
     * Only incidents where this ticket is still linked (staff may have unlinked it in the panel).
     */
    private List<String> stillLinked(List<String> ids, String channel) {
        List<String> out = new ArrayList<>();
        for (String id : ids) {
            try {
                for (JsonElement e : incidents.tickets(id))
                    if (e instanceof JsonObject o && channel.equals(str(o, "channel"))) {
                        out.add(id);
                        break;
                    }
            } catch (RuntimeException ignored) {
            }
        }
        if (out.size() != ids.size()) {
            if (out.isEmpty()) linked.remove(channel);
            else linked.put(channel, new ArrayList<>(out));
        }
        return out;
    }

    private void capture(String id, String channel, JsonObject m, boolean isBot) {
        JsonObject author = m.get("author") instanceof JsonObject a ? a : new JsonObject();
        JsonObject x = new JsonObject();
        x.addProperty("id", str(m, "id"));
        x.addProperty("atMs", time(str(m, "timestamp")));
        x.addProperty("author", Redactor.clean(userName(author), 60));
        if (isBot) x.addProperty("bot", true);
        x.addProperty("text", Redactor.clean(ClientUploads.redact(messageText(m)), MAX_TEXT));
        JsonArray files = new JsonArray();
        if (m.get("attachments") instanceof JsonArray at) for (JsonElement e : at)
            if (e instanceof JsonObject f && files.size() < 10) files.add(Redactor.clean(str(f, "filename"), 100));
        if (!files.isEmpty()) x.add("files", files);
        try {
            incidents.addTicketMessage(id, channel, x);
        } catch (RuntimeException ignored) {
        }
    }

    private void attachments(List<String> ids, JsonObject m, JsonObject author) {
        DiscordBot b = bot.get();
        if (b == null || !(m.get("attachments") instanceof JsonArray at)) return;
        int n = 0;
        for (JsonElement e : at) {
            if (!(e instanceof JsonObject f) || n++ >= 3) continue;
            String name = str(f, "filename").toLowerCase(Locale.ROOT);
            long size = f.has("size") ? f.get("size").getAsLong() : Long.MAX_VALUE;
            if (!(name.endsWith(".log") || name.endsWith(".txt")) || size > MAX_FILE) continue;
            String fname = Redactor.clean(str(f, "filename"), 100);
            b.downloadText(str(f, "url"), (int) MAX_FILE).thenAccept(text -> {
                if (text == null || text.isBlank()) return;
                for (String id : ids) {
                    try {
                        incidents.addLogText(id, "discord-" + fname, ClientUploads.redact(text), "Discord: " + Redactor.clean(userName(author), 40), "Discord ticket");
                        host.incidentChanged(id);
                    } catch (RuntimeException ignored) {
                    }
                }
                host.analysisChanged();
            });
        }
    }

    private void suggest(String channel, JsonObject m, String text, JsonObject author, boolean isBot) {
        DiscordSettings s = settings.get();
        DiscordBot b = bot.get();
        if (b == null) return;
        long now = System.currentTimeMillis();
        IncidentView best = null;
        String why = null;
        // 1. the ticket author's linked Minecraft account (Simple Discord Link)
        if (!isBot && s.useSdlink && sdlink != null) {
            SdLinkAccounts.Account acc = sdlink.forDiscord(str(author, "id"));
            if (acc != null) {
                best = newestOf(acc.uuid(), acc.name(), now);
                if (best != null)
                    why = "The ticket's author is linked to the Minecraft account " + acc.name() + ", which had a recorded crash recently.";
            }
        }
        // 2. a player with a recent incident named in the message (whole word)
        if (best == null) {
            Map<String, IncidentView> recent = new HashMap<>();
            for (IncidentView v : host.views())
                if (v.name() != null && NAME.matcher(v.name()).matches() && now - v.timeMs() <= SUGGEST_WINDOW_MS)
                    recent.merge(v.name().toLowerCase(Locale.ROOT), v, (a, c) -> a.timeMs() >= c.timeMs() ? a : c);
            for (String w : text.split("[^A-Za-z0-9_]+")) {
                IncidentView v = recent.get(w.toLowerCase(Locale.ROOT));
                if (v != null && (best == null || v.timeMs() > best.timeMs())) {
                    best = v;
                    why = "The player " + v.name() + " is named in this ticket and had a recorded crash recently.";
                }
            }
        }
        if (best == null) return;
        suggested.put(channel, now);
        String t = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC).format(Instant.ofEpochMilli(best.timeMs()));
        b.post(channel, DiscordPosts.suggestion(IncidentCode.of(best.id()), best.name(), t, why, best.id()));
    }

    private IncidentView newestOf(String uuid, String name, long now) {
        IncidentView best = null;
        for (IncidentView v : host.views()) {
            boolean same = (v.uuid() != null && !v.uuid().isEmpty() && v.uuid().equalsIgnoreCase(uuid)) || (name != null && !name.isEmpty() && name.equalsIgnoreCase(v.name()));
            if (same && now - v.timeMs() <= SUGGEST_WINDOW_MS && (best == null || v.timeMs() > best.timeMs())) best = v;
        }
        return best;
    }

    // ---------------------------------------------------------------- buttons, forms, commands

    private void interaction(JsonObject d) {
        DiscordBot b = bot.get();
        if (b == null) return;
        String iid = str(d, "id"), token = str(d, "token");
        int type = d.has("type") ? d.get("type").getAsInt() : 0;
        JsonObject data = d.get("data") instanceof JsonObject x ? x : new JsonObject();
        JsonObject member = d.get("member") instanceof JsonObject x ? x : new JsonObject();
        JsonObject user = member.get("user") instanceof JsonObject u ? u : d.get("user") instanceof JsonObject u2 ? u2 : new JsonObject();
        String by = "Discord: " + Redactor.clean(userName(user), 40);
        boolean staff = isStaff(member);
        try {
            switch (type) {
                case 2 -> command(iid, token, str(data, "name"), data, user, staff, by);
                case 3 -> component(iid, token, str(data, "custom_id"), d, staff, by);
                case 5 -> {
                    if (str(data, "custom_id").equals("cf:bugformm")) submitBugForm(iid, token, d);
                    else modal(iid, token, str(data, "custom_id"), data, staff, by);
                }
                default -> {
                }
            }
        } catch (Refused e) {
            reply(iid, token, DiscordPosts.simple("Not done", e.getMessage(), 0xF85149), true);
        } catch (RuntimeException e) {
            log.accept("Discord interaction failed: " + e.getClass().getSimpleName());
            reply(iid, token, DiscordPosts.simple("Something went wrong", "See the server log.", 0xF85149), true);
        }
    }

    private boolean isStaff(JsonObject member) {
        DiscordSettings s = settings.get();
        if (member.get("roles") instanceof JsonArray roles)
            for (JsonElement r : roles) if (s.staffRoles.contains(r.getAsString())) return true;
        try {
            return member.has("permissions") && new BigInteger(member.get("permissions").getAsString()).and(BigInteger.valueOf(ADMINISTRATOR)).signum() != 0;
        } catch (RuntimeException e) {
            return false;
        }
    }

    private void command(String iid, String token, String name, JsonObject data, JsonObject user, boolean staff, String by) {
        DiscordSettings s = settings.get();
        String arg = "";
        if (data.get("options") instanceof JsonArray opts && !opts.isEmpty() && opts.get(0) instanceof JsonObject o)
            arg = str(o, "value").strip();
        switch (name) {
            case "status" -> reply(iid, token, statusMessage(), false);
            case "incident" -> {
                String code = IncidentCode.parse(arg);
                String id = code == null ? null : IncidentService.findByCode(code, host.views());
                if (id == null) {
                    reply(iid, token, DiscordPosts.simple("Unknown incident ID", "No recorded incident has the ID " + Redactor.clean(arg, 20) + ".", 0x8B949E), true);
                    return;
                }
                reply(iid, token, staff ? staffView(id) : DiscordPosts.forPlayers(incidents.detail(id), incidents.playerFixText(id), "Incident " + IncidentCode.of(id)), true);
            }
            case "knownissues" -> {
                List<IncidentService.KnownIssue> list = incidents.knownIssues(10);
                if (list.isEmpty()) {
                    reply(iid, token, DiscordPosts.simple("No known issues right now", "If something goes wrong, report it in game with /bugreport.", 0x3FB950), true);
                    return;
                }
                StringBuilder b = new StringBuilder();
                for (IncidentService.KnownIssue k : list) {
                    b.append("\u2022 ");
                    if (!k.forWhat().isEmpty()) b.append("**").append(DiscordPosts.safe(String.join("; ", k.forWhat()), 200)).append("**: ");
                    b.append(DiscordPosts.safe(k.text(), 300)).append('\n');
                }
                reply(iid, token, DiscordPosts.simple("Known issues and what fixes them", b.toString(), 0x58A6FF), true);
            }
            case "lastcrash" -> {
                IncidentView v;
                if (!arg.isEmpty()) {
                    if (!staff)
                        throw new Refused("Only staff can look up other players. Leave the name empty to see your own last crash.");
                    v = newest(arg, null);
                } else {
                    SdLinkAccounts.Account acc = s.useSdlink && sdlink != null ? sdlink.forDiscord(str(user, "id")) : null;
                    if (acc == null)
                        throw new Refused("Your Discord account is not linked to a Minecraft account (Simple Discord Link). Give staff your incident ID instead: you see it in game with /lastcrash.");
                    v = newest(acc.name(), acc.uuid());
                }
                if (v == null) {
                    reply(iid, token, DiscordPosts.simple("No recorded crash", "Nothing recorded for that player.", 0x8B949E), true);
                    return;
                }
                reply(iid, token, staff ? staffView(v.id()) : DiscordPosts.forPlayers(incidents.detail(v.id()), incidents.playerFixText(v.id()), "Your last crash"), true);
            }
            default -> reply(iid, token, DiscordPosts.simple("Unknown command", "", 0x8B949E), true);
        }
    }

    private IncidentView newest(String name, String uuid) {
        IncidentView best = null;
        for (IncidentView v : host.views()) {
            boolean same = (uuid != null && v.uuid() != null && v.uuid().equalsIgnoreCase(uuid)) || (v.name() != null && v.name().equalsIgnoreCase(name));
            if (same && (best == null || v.timeMs() > best.timeMs())) best = v;
        }
        return best;
    }

    /**
     * The ticket answer for this incident as it is now.
     */
    JsonObject answerFor(String id) {
        return DiscordPosts.ticketAnswer(incidents.detail(id), incidents.playerFixText(id), host.incidentLink(id), settings.get().buttons);
    }

    /**
     * The incident changed: bring the bot's answers in its open tickets up to date.
     */
    public void refreshAnswers(String id) {
        DiscordBot b = bot.get();
        if (b == null || !settings.get().tickets) return;
        JsonArray tks;
        try {
            tks = incidents.tickets(id);
        } catch (RuntimeException e) {
            return;
        }
        JsonObject msg = null;
        for (JsonElement e : tks) {
            if (!(e instanceof JsonObject t) || t.has("closedAtMs") || str(t, "answer").isEmpty()) continue;
            if (msg == null) {
                try {
                    msg = answerFor(id);
                } catch (RuntimeException ex) {
                    return;
                }
            }
            b.edit(str(t, "channel"), str(t, "answer"), msg);
        }
    }

    private JsonObject staffView(String id) {
        JsonObject detail = incidents.detail(id);
        JsonObject msg = DiscordPosts.incident(detail, null, "medium", host.incidentLink(id), null);
        if (settings.get().buttons) DiscordPosts.addStaffButtons(msg, detail);
        if (host.incidentLink(id) == null) {
            JsonObject e = msg.getAsJsonArray("embeds").get(0).getAsJsonObject();
            JsonObject f = new JsonObject();
            f.addProperty("text", DiscordPosts.idLabel(detail) + " " + IncidentCode.of(id) + "  ·  No panel link: set panel.publicUrl in the panel's Settings.");
            e.add("footer", f);
        }
        return msg;
    }

    private JsonObject statusMessage() {
        JsonObject st = host.liveStatus();
        if (st == null) return DiscordPosts.simple("Minecraft server", "No live data yet.", 0x8B949E);
        StringBuilder b = new StringBuilder();
        if (st.has("tps")) b.append("**TPS:** ").append(st.get("tps").getAsString()).append('\n');
        if (st.has("players")) b.append("**Players online:** ").append(st.get("players").getAsInt()).append('\n');
        if (st.has("upFor")) b.append("**Running for:** ").append(st.get("upFor").getAsString()).append('\n');
        if (st.has("lastServerCrash"))
            b.append("**Last server crash:** ").append(st.get("lastServerCrash").getAsString()).append('\n');
        double tps = st.has("tpsValue") ? st.get("tpsValue").getAsDouble() : 20;
        return DiscordPosts.simple("Minecraft server", b.toString(), tps < 15 ? 0xF85149 : tps < 19 ? 0xD29922 : 0x3FB950);
    }

    private void component(String iid, String token, String cid, JsonObject d, boolean staff, String by) {
        if (cid.equals("cf:bugform:open")) {
            openBugForm(iid, token, d);
            return;
        }   // for everyone, not only staff
        String[] p = cid.split(":", 4);
        if (p.length < 3 || !p[0].equals("cf")) return;
        if (!staff)
            throw new Refused("Only staff can use these buttons" + (settings.get().staffRoles.isEmpty() ? " (no staff role is set in the CrashForensics settings; Administrators can)." : "."));
        switch (p[1]) {
            case "st" -> {
                if (p.length < 4) return;
                String status = p[2], id = p[3];
                if (!List.of("new", "investigating", "false_positive").contains(status)) return;
                incidents.setStatus(id, status, by);
                AuditLog.note(by, "discord", "status", IncidentCode.of(id), status);
                host.incidentChanged(id);
                reply(iid, token, DiscordPosts.simple("Status changed", IncidentCode.of(id) + " is now " + switch (status) {
                    case "new" -> "open again";
                    case "investigating" -> "being investigated";
                    default -> "a false positive";
                } + ".", 0x3FB950), true);
            }
            case "resolve" -> modalResolve(iid, token, p[2]);
            case "asklog" -> {
                if (p.length < 3) return;
                String m = host.askForLog(p[2], by);
                AuditLog.note(by, "discord", "ask-log", IncidentCode.of(p[2]), "");
                host.incidentChanged(p[2]);
                reply(iid, token, DiscordPosts.simple("Asked for the log", m, 0x58A6FF), true);
            }
            case "fixok" -> {
                if (p.length < 4) return;
                incidents.confirmFix(p[3], p[2], by);
                AuditLog.note(by, "discord", "fix-worked", IncidentCode.of(p[3]), "fix " + p[2]);
                host.incidentChanged(p[3]);
                host.analysisChanged();
                reply(iid, token, DiscordPosts.simple("Counted", "This fix worked for " + IncidentCode.of(p[3]) + " too. The incident is resolved.", 0x3FB950), true);
            }
            case "link" -> {
                String id = p[2], channel = str(d, "channel_id"), guild = str(d, "guild_id");
                link(id, guild, channel, by, false);
                String answerId = d.get("message") instanceof JsonObject mo ? str(mo, "id") : "";
                if (!answerId.isEmpty()) incidents.setTicketAnswer(id, channel, answerId);
                JsonObject r = new JsonObject();
                r.addProperty("type", 7);
                r.add("data", answerFor(id));
                bot.get().respond(iid, token, r);
            }
            case "details" -> reply(iid, token, staffView(p[2]), true);
            case "nolink" ->
                    update(iid, token, DiscordPosts.simple("Not linked", "Marked as not related by staff.", 0x8B949E));
            default -> {
            }
        }
    }

    /**
     * The "Resolve" form: what fixed it, which log findings and mods the fix belongs to (a multi-select, like the panel's
     * ticks; the probable causes are pre-selected), and whether players are told. Selected findings decide which later
     * crashes the fix is suggested for; with none selected the fix stays with this incident only.
     */
    private void modalResolve(String iid, String token, String id) {
        JsonObject fix = new JsonObject();
        fix.addProperty("type", 4);
        fix.addProperty("custom_id", "fix");
        fix.addProperty("style", 2);
        fix.addProperty("required", false);
        fix.addProperty("max_length", 300);
        fix.addProperty("placeholder", "e.g. Updated Create to 6.0.4");
        JsonArray rows = new JsonArray();
        rows.add(label("What fixed it?", "Leave empty to only mark it resolved.", fix));

        List<IncidentService.FixTarget> targets = new ArrayList<>();
        try {
            for (IncidentService.FixTarget ft : incidents.fixTargets(id)) if (targets.size() < 25) targets.add(ft);
        } catch (RuntimeException ignored) {
        }
        if (!targets.isEmpty()) {
            JsonObject sel = new JsonObject();
            sel.addProperty("type", 3);
            sel.addProperty("custom_id", "targets");
            sel.addProperty("min_values", 0);
            sel.addProperty("max_values", targets.size());
            sel.addProperty("required", false);
            sel.addProperty("placeholder", "None: the fix stays with this incident only");
            JsonArray opts = new JsonArray();
            for (IncidentService.FixTarget ft : targets) {
                JsonObject o = new JsonObject();
                String role = switch (ft.role()) {
                    case "root" -> "probable cause";
                    case "fallout" -> "knock-on effect";
                    case "diff" -> "mod difference";
                    case "word" -> "in the text";
                    default -> "also noticed";
                };
                o.addProperty("label", cut(ft.label(), 100));
                o.addProperty("value", cut(ft.key(), 100));
                o.addProperty("description", role);
                if (ft.role().equals("root")) o.addProperty("default", true);
                opts.add(o);
            }
            sel.add("options", opts);
            rows.add(label("It belongs to", "Later crashes with these findings get this fix suggested.", sel));
        }

        JsonObject words = new JsonObject();
        words.addProperty("type", 4);
        words.addProperty("custom_id", "words");
        words.addProperty("style", 1);
        words.addProperty("required", false);
        words.addProperty("max_length", 200);
        words.addProperty("placeholder", "e.g. elytra, invisible block");
        rows.add(label("Words from the text (optional)", "Comma-separated. Later reports and incidents that say them get this fix suggested.", words));

        JsonObject tell = new JsonObject();
        tell.addProperty("type", 3);
        tell.addProperty("custom_id", "tell");
        tell.addProperty("min_values", 1);
        tell.addProperty("max_values", 1);
        JsonArray yn = new JsonArray();
        for (String[] o : new String[][]{{"no", "No, staff only"}, {"yes", "Yes, tell the player(s) in game"}}) {
            JsonObject x = new JsonObject();
            x.addProperty("label", o[1]);
            x.addProperty("value", o[0]);
            if (o[0].equals("no")) x.addProperty("default", true);
            yn.add(x);
        }
        tell.add("options", yn);
        rows.add(label("Tell players this fix?", "They see the fix text when they join after a matching crash.", tell));

        JsonObject data = new JsonObject();
        data.addProperty("custom_id", ("cf:resolvem:" + id).length() > 100 ? "cf:resolvem:" + id.substring(0, 88) : "cf:resolvem:" + id);
        data.addProperty("title", "Resolve " + IncidentCode.of(id));
        data.add("components", rows);
        JsonObject r = new JsonObject();
        r.addProperty("type", 9);
        r.add("data", data);
        bot.get().respond(iid, token, r);
    }

    // ---------------------------------------------------------------- bug reports from Discord (the "Report a problem" button)

    /**
     * The Discord user who pressed the button (member.user in a server).
     */
    private static JsonObject userOf(JsonObject d) {
        JsonObject member = d.get("member") instanceof JsonObject x ? x : new JsonObject();
        return member.get("user") instanceof JsonObject u ? u : d.get("user") instanceof JsonObject u2 ? u2 : new JsonObject();
    }

    /**
     * The form: Minecraft name (left out when Simple Discord Link knows them), what happened, where and when.
     */
    private void openBugForm(String iid, String token, JsonObject d) {
        DiscordSettings s = settings.get();
        SdLinkAccounts.Account acc = s.useSdlink && sdlink != null ? sdlink.forDiscord(str(userOf(d), "id")) : null;
        JsonArray rows = new JsonArray();
        if (acc == null) {
            JsonObject name = new JsonObject();
            name.addProperty("type", 4);
            name.addProperty("custom_id", "name");
            name.addProperty("style", 1);
            name.addProperty("required", true);
            name.addProperty("min_length", 3);
            name.addProperty("max_length", 16);
            name.addProperty("placeholder", "Your name in Minecraft");
            rows.add(label("Minecraft name", "So staff know whose game it is.", name));
        }
        JsonObject what = new JsonObject();
        what.addProperty("type", 4);
        what.addProperty("custom_id", "what");
        what.addProperty("style", 2);
        what.addProperty("required", true);
        what.addProperty("min_length", 5);
        what.addProperty("max_length", 1000);
        what.addProperty("placeholder", "What happened? What did you do just before?");
        rows.add(label("What happened?", null, what));
        JsonObject where = new JsonObject();
        where.addProperty("type", 4);
        where.addProperty("custom_id", "where");
        where.addProperty("style", 1);
        where.addProperty("required", false);
        where.addProperty("max_length", 200);
        where.addProperty("placeholder", "e.g. near spawn, around 20:15, in the Nether at 120 64 -30");
        rows.add(label("Where and when? (optional)", null, where));
        JsonObject files = new JsonObject();
        files.addProperty("type", 19);   // file upload
        files.addProperty("custom_id", "files");
        files.addProperty("min_values", 0);
        files.addProperty("max_values", 5);
        files.addProperty("required", false);
        rows.add(label("Pictures or files (optional)", "Screenshots (PNG or JPEG, up to 3 MB) or text files such as logs (up to 1 MB).", files));
        JsonObject data = new JsonObject();
        data.addProperty("custom_id", "cf:bugformm");
        data.addProperty("title", acc == null ? "Report a problem" : cut("Report a problem (" + acc.name() + ")", 45));
        data.add("components", rows);
        JsonObject r = new JsonObject();
        r.addProperty("type", 9);
        r.add("data", data);
        bot.get().respond(iid, token, r);
    }

    /**
     * The form was sent: the Minecraft name (from Simple Discord Link, else typed and checked), what happened, where and
     * when. Recorded like /bugreport (same limits), with a note who sent it from Discord. The answer only they see.
     */
    private void submitBugForm(String iid, String token, JsonObject d) {
        DiscordSettings s = settings.get();
        JsonObject data = d.get("data") instanceof JsonObject x ? x : new JsonObject();
        JsonObject user = userOf(d);
        Map<String, List<String>> v = formValues(data.get("components"), new HashMap<>());
        String what = v.getOrDefault("what", List.of("")).stream().findFirst().orElse("").strip();
        String where = v.getOrDefault("where", List.of("")).stream().findFirst().orElse("").strip();
        SdLinkAccounts.Account acc = s.useSdlink && sdlink != null ? sdlink.forDiscord(str(user, "id")) : null;
        String name = acc != null ? acc.name() : v.getOrDefault("name", List.of("")).stream().findFirst().orElse("").strip();
        String uuid = acc != null ? acc.uuid() : null;
        if (!name.matches("[A-Za-z0-9_]{3,16}"))
            throw new Refused("That is not a Minecraft name (3 to 16 letters, digits or _).");
        if (what.length() < 5) throw new Refused("Please describe the problem in a few words.");
        String text = what + (where.isEmpty() ? "" : "\nWhere and when: " + where);
        String id = host.playerReport(name, uuid, text);
        String sender = Redactor.clean(userName(user), 40);
        try {
            incidents.addNote(id, "Discord", "Sent with the Discord form by " + sender + " as " + name
                    + (acc != null ? " (Discord account linked to " + acc.name() + " by Simple Discord Link)." : "."));
        } catch (RuntimeException ignored) {
        }
        host.incidentChanged(id);
        String code = IncidentCode.of(id);
        log.accept("Discord: bug report " + id + " sent with the form by " + sender + " for " + name);
        List<JsonObject> attachments = attachments(data, v.getOrDefault("files", List.of()));
        reply(iid, token, DiscordPosts.simple("Thanks, your report was sent", "Its ID is **" + code + "**. Staff will look at it" + (acc != null ? "; you get a message in game when they do." : "; if you play as " + name + ", you get a message in game when they do.")
                + (attachments.isEmpty() ? " To add pictures or more details later, open a ticket and mention " + code + "." : " Your " + attachments.size() + " file" + (attachments.size() == 1 ? " is" : "s are") + " being added to it."), 0x3FB950), true);
        if (!attachments.isEmpty()) {
            Thread t = new Thread(() -> addFormFiles(id, name, attachments), "CrashForensics-DiscordFiles");
            t.setDaemon(true);
            t.start();
        }
    }

    private static final java.util.Set<String> TEXT_FILES = java.util.Set.of("txt", "log", "json", "json5", "toml", "cfg", "conf", "properties", "yml", "yaml", "csv", "md", "ini");

    /** The files sent with the form: {filename, url, size, content_type}, from the interaction's resolved attachments. */
    private static List<JsonObject> attachments(JsonObject data, List<String> ids) {
        List<JsonObject> out = new ArrayList<>();
        if (!(data.get("resolved") instanceof JsonObject r) || !(r.get("attachments") instanceof JsonObject all)) return out;
        for (String aid : ids) if (all.get(aid) instanceof JsonObject a && out.size() < 5) out.add(a);
        return out;
    }

    /**
     * Downloads the form's files and adds them to the report like the in-game window does: up to 3 pictures (PNG or
     * JPEG, 3 MB) and 3 text files (1 MB). Anything else is listed in a note instead.
     */
    private void addFormFiles(String id, String name, List<JsonObject> attachments) {
        DiscordBot b = bot.get();
        if (b == null) return;
        JsonArray files = new JsonArray(), images = new JsonArray();
        List<String> skipped = new ArrayList<>();
        for (JsonObject a : attachments) {
            String fn = Redactor.clean(str(a, "filename"), 80), url = str(a, "url");
            String ext = fn.contains(".") ? fn.substring(fn.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT) : "";
            String type = str(a, "content_type").toLowerCase(java.util.Locale.ROOT);
            try {
                if (type.startsWith("image/png") || type.startsWith("image/jpeg") || ext.matches("png|jpe?g")) {
                    if (images.size() >= IncidentStore.MAX_IMAGES) { skipped.add(fn + " (only " + IncidentStore.MAX_IMAGES + " pictures)"); continue; }
                    byte[] d = b.downloadBytes(url, IncidentStore.MAX_IMAGE_BYTES).get(30, java.util.concurrent.TimeUnit.SECONDS);
                    if (d == null || IncidentStore.imageType(d) == null) { skipped.add(fn + " (not a PNG or JPEG of at most 3 MB)"); continue; }
                    JsonObject i = new JsonObject();
                    i.addProperty("data", java.util.Base64.getEncoder().encodeToString(d));
                    images.add(i);
                } else if (TEXT_FILES.contains(ext) || type.startsWith("text/")) {
                    if (files.size() >= 3) { skipped.add(fn + " (only 3 text files)"); continue; }
                    String text = b.downloadText(url, 1_000_000).get(30, java.util.concurrent.TimeUnit.SECONDS);
                    if (text == null || text.isBlank()) { skipped.add(fn + " (empty, not text, or larger than 1 MB)"); continue; }
                    JsonObject f = new JsonObject();
                    f.addProperty("name", fn);
                    f.addProperty("kind", ext.equals("log") ? "log" : "other");
                    f.addProperty("text", text);
                    files.add(f);
                } else skipped.add(fn + " (only pictures and text files can be attached)");
            } catch (Exception e) {
                skipped.add(fn + " (download failed)");
            }
        }
        try {
            if (!files.isEmpty() || !images.isEmpty()) {
                JsonObject body = new JsonObject();
                body.add("files", files);
                body.add("images", images);
                incidents.attachReport(id, name, body);
            }
            if (!skipped.isEmpty()) incidents.addNote(id, "Discord", "Not attached from the form: " + String.join(", ", skipped) + ".");
            log.accept("Discord: " + (files.size() + images.size()) + " file(s) from the form added to bug report " + id + (skipped.isEmpty() ? "" : ", " + skipped.size() + " left out"));
        } catch (RuntimeException e) {
            log.accept("Discord: the form's files could not be added to " + id + ": " + e.getMessage());
        }
        host.incidentChanged(id);
    }

    /**
     * A labelled form field (Discord's Label component: title up to 45 characters, description up to 100).
     */
    private static JsonObject label(String title, String description, JsonObject component) {
        JsonObject l = new JsonObject();
        l.addProperty("type", 18);
        l.addProperty("label", cut(title, 45));
        if (description != null) l.addProperty("description", cut(description, 100));
        l.add("component", component);
        return l;
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    /**
     * Every value the form sent, by custom_id: text inputs give one value, selects a list. Walks old and new layouts.
     */
    static Map<String, List<String>> formValues(JsonElement e, Map<String, List<String>> out) {
        if (e instanceof JsonArray a) for (JsonElement x : a) formValues(x, out);
        else if (e instanceof JsonObject o) {
            String cid = str(o, "custom_id");
            if (!cid.isEmpty()) {
                List<String> vals = new ArrayList<>();
                if (o.get("values") instanceof JsonArray va) for (JsonElement v : va) vals.add(v.getAsString());
                else if (o.has("value")) vals.add(str(o, "value"));
                out.put(cid, vals);
            }
            if (o.has("components")) formValues(o.get("components"), out);
            if (o.has("component")) formValues(o.get("component"), out);
        }
        return out;
    }

    private void modal(String iid, String token, String cid, JsonObject data, boolean staff, String by) {
        if (!cid.startsWith("cf:resolvem:")) return;
        if (!staff) throw new Refused("Only staff can resolve incidents.");
        String id = cid.substring("cf:resolvem:".length());
        Map<String, List<String>> v = formValues(data.get("components"), new HashMap<>());
        String fixText = v.getOrDefault("fix", List.of("")).stream().findFirst().orElse("").strip();
        boolean tell = v.getOrDefault("tell", List.of("no")).contains("yes");
        // only findings this incident really has (the form's values come from Discord: untrusted)
        Set<String> allowed = new HashSet<>();
        for (IncidentService.FixTarget t : incidents.fixTargets(id)) allowed.add(t.key());
        List<String> targets = new ArrayList<>(v.getOrDefault("targets", List.of()).stream().filter(allowed::contains).toList());
        for (String w : v.getOrDefault("words", List.of("")).stream().findFirst().orElse("").split(","))
            if (!w.isBlank() && targets.size() < 30) targets.add("word:" + w.strip());
        String note = "";
        if (!fixText.isEmpty()) {
            try {
                incidents.addFix(id, fixText, tell, targets, by);
            } catch (Refused e) {
                reply(iid, token, DiscordPosts.simple("Not saved", e.getMessage() + " Nothing was changed.", 0xF85149), true);
                return;
            }
            note = targets.isEmpty()
                    ? " The fix was saved for this incident only (no findings selected, so it is not suggested for others)" + (tell ? "; the player will be told." : ".")
                    : " The fix was saved for " + targets.size() + " finding" + (targets.size() == 1 ? "" : "s") + " and will be suggested for crashes that have " + (targets.size() == 1 ? "it" : "them") + (tell ? "; players will be told." : ".");
        }
        incidents.setStatus(id, "resolved", by);
        AuditLog.note(by, "discord", fixText.isEmpty() ? "status" : "fix", IncidentCode.of(id), fixText.isEmpty() ? "resolved" : fixText);
        host.incidentChanged(id);
        host.analysisChanged();
        reply(iid, token, DiscordPosts.simple("Resolved", IncidentCode.of(id) + " is resolved." + note, 0x3FB950), true);
    }

    private void reply(String iid, String token, JsonObject message, boolean ephemeral) {
        DiscordBot b = bot.get();
        if (b == null) return;
        if (ephemeral) message.addProperty("flags", 64);
        message.remove("content");
        JsonObject r = new JsonObject();
        r.addProperty("type", 4);
        r.add("data", message);
        b.respond(iid, token, r);
    }

    private void update(String iid, String token, JsonObject message) {
        DiscordBot b = bot.get();
        if (b == null) return;
        message.add("components", new JsonArray());
        JsonObject r = new JsonObject();
        r.addProperty("type", 7);
        r.add("data", message);
        b.respond(iid, token, r);
    }

    // ---------------------------------------------------------------- small helpers

    private static String userName(JsonObject u) {
        String g = str(u, "global_name");
        return !g.isEmpty() ? g : str(u, "username");
    }

    private static long time(String iso) {
        try {
            return OffsetDateTime.parse(iso).toInstant().toEpochMilli();
        } catch (RuntimeException e) {
            return System.currentTimeMillis();
        }
    }

    private static String str(JsonObject o, String k) {
        return o != null && o.get(k) != null && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }
}
