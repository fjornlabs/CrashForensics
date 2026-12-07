package com.fjornlabs.crashforensics.core;

import com.google.gson.*;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * The bot's live connection to Discord (the gateway), so it can see messages in ticket channels, button clicks and slash
 * commands. Only an outgoing secure WebSocket to gateway.discord.gg: nothing listens on this server.
 * <ul>
 *   <li>Heartbeats as Discord asks; a missed answer means a dead connection, which is dropped and resumed.</li>
 *   <li>Reconnects by itself (resuming the session when Discord allows it), waiting longer after each failure, up to a minute.</li>
 *   <li>If the Message Content intent is not switched on for the bot, it reconnects without it: buttons and commands still work,
 *       reading ticket messages does not (reported in the status).</li>
 *   <li>A wrong token stops it for good (until the settings change). Events are handed to the listener on its own thread and
 *       never block the connection; each message is at most 4 MB.</li>
 * </ul>
 */
public final class DiscordGateway {
    public static final int GUILDS = 1, GUILD_MESSAGES = 1 << 9, MESSAGE_CONTENT = 1 << 15;
    private static final String URL = "wss://gateway.discord.gg/?v=10&encoding=json";
    private static final int MAX_FRAME = 4 * 1024 * 1024;

    /**
     * Called on the gateway's event thread, one at a time.
     */
    public interface Listener {
        void event(String type, JsonObject data);
    }

    private final String token;
    private final Listener listener;
    private final Consumer<String> log, info;   // log = something to look at, info = all is well
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "CrashForensics-DiscordGateway"));
    private final ScheduledExecutorService events = Executors.newSingleThreadScheduledExecutor(r -> daemon(r, "CrashForensics-DiscordEvents"));
    private volatile int intents;
    private volatile WebSocket ws;
    private volatile boolean stopped, acked = true, contentAllowed = true;
    private volatile Integer seq;
    private volatile String sessionId, resumeUrl;
    private volatile ScheduledFuture<?> heartbeat;
    private volatile long backoffMs = 1000;
    private volatile String status = "connecting";
    private final StringBuilder frame = new StringBuilder();
    private int generation;   // guarded by this: ignore callbacks from an old connection

    public DiscordGateway(String token, int intents, Listener listener, Consumer<String> log, Consumer<String> info) {
        this.token = token;
        this.intents = intents;
        this.listener = listener;
        this.log = log;
        this.info = info;
    }

    private static Thread daemon(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    public String status() {
        return status;
    }

    /**
     * False when Discord refused the Message Content intent (ticket messages cannot be read).
     */
    public boolean contentAllowed() {
        return contentAllowed;
    }

    public void start() {
        timer.execute(() -> connect(false));
    }

    public void stop() {
        stopped = true;
        WebSocket w = ws;
        if (w != null) try {
            w.sendClose(1000, "bye");
        } catch (RuntimeException ignored) {
        }
        timer.shutdownNow();
        events.shutdownNow();
    }

    private void connect(boolean resume) {
        if (stopped) return;
        int gen;
        synchronized (this) {
            gen = ++generation;
            frame.setLength(0);
        }
        String base = resume && resumeUrl != null && resumeUrl.startsWith("wss://") ? resumeUrl + "/?v=10&encoding=json" : URL;
        if (!resume) {
            sessionId = null;
            seq = null;
        }
        status = "connecting";
        http.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(15)).buildAsync(URI.create(base), new L(gen)).whenComplete((w, err) -> {
            if (err != null) {
                status = "could not connect (" + err.getClass().getSimpleName() + ")";
                retry(true);
                return;
            }
            synchronized (DiscordGateway.this) {
                if (gen == generation && ws == null) ws = w;
            }
        });
    }

    private void retry(boolean resume) {
        if (stopped) return;
        ScheduledFuture<?> hb = heartbeat;
        if (hb != null) hb.cancel(false);
        long wait = backoffMs;
        backoffMs = Math.min(60_000, backoffMs * 2);
        try {
            timer.schedule(() -> connect(resume), wait + ThreadLocalRandom.current().nextLong(500), TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
        }
    }

    private void send(JsonObject o) {
        WebSocket w = ws;
        if (w == null || stopped) return;
        try {
            w.sendText(o.toString(), true);
        } catch (RuntimeException ignored) {
        }
    }

    private void handle(String text, int gen) {
        JsonObject m;
        try {
            m = JsonParser.parseString(text).getAsJsonObject();
        } catch (RuntimeException e) {
            return;
        }
        int op = m.has("op") ? m.get("op").getAsInt() : -1;
        switch (op) {
            case 10 -> {   // hello: start heartbeating, then identify or resume
                long every = m.getAsJsonObject("d").get("heartbeat_interval").getAsLong();
                ScheduledFuture<?> hb = heartbeat;
                if (hb != null) hb.cancel(false);
                acked = true;
                heartbeat = timer.scheduleAtFixedRate(() -> beat(gen), (long) (every * ThreadLocalRandom.current().nextDouble()), every, TimeUnit.MILLISECONDS);
                if (sessionId != null && seq != null) {
                    JsonObject d = new JsonObject();
                    d.addProperty("token", token);
                    d.addProperty("session_id", sessionId);
                    d.addProperty("seq", seq);
                    JsonObject o = new JsonObject();
                    o.addProperty("op", 6);
                    o.add("d", d);
                    send(o);
                } else identify();
            }
            case 11 -> acked = true;
            case 1 -> beatNow();
            case 7 -> reconnect(true);   // Discord asks to reconnect
            case 9 -> {                  // invalid session
                boolean resumable = m.get("d") != null && m.get("d").isJsonPrimitive() && m.get("d").getAsBoolean();
                if (!resumable) {
                    sessionId = null;
                    seq = null;
                }
                try {
                    timer.schedule(() -> reconnect(resumable), 1000 + ThreadLocalRandom.current().nextLong(4000), TimeUnit.MILLISECONDS);
                } catch (RejectedExecutionException ignored) {
                }
            }
            case 0 -> {
                if (m.get("s") != null && !m.get("s").isJsonNull()) seq = m.get("s").getAsInt();
                String type = m.has("t") && !m.get("t").isJsonNull() ? m.get("t").getAsString() : "";
                JsonObject d = m.get("d") instanceof JsonObject x ? x : new JsonObject();
                if (type.equals("READY")) {
                    sessionId = d.has("session_id") ? d.get("session_id").getAsString() : null;
                    resumeUrl = d.has("resume_gateway_url") ? d.get("resume_gateway_url").getAsString() : null;
                    backoffMs = 1000;
                    status = "connected" + (contentAllowed ? "" : " (without Message Content: ticket messages cannot be read)");
                    int guilds = d.get("guilds") instanceof JsonArray ga ? ga.size() : 0;
                    (contentAllowed ? info : log).accept("Discord: listening (" + guilds + " server" + (guilds == 1 ? "" : "s") + ")" + (contentAllowed ? "" : "; without Message Content, so ticket messages cannot be read"));
                } else if (type.equals("RESUMED")) {
                    backoffMs = 1000;
                    status = "connected" + (contentAllowed ? "" : " (without Message Content: ticket messages cannot be read)");
                }
                try {
                    events.execute(() -> {
                        try {
                            listener.event(type, d);
                        } catch (RuntimeException e) {
                            log.accept("Discord event " + type + " failed: " + e.getClass().getSimpleName());
                        }
                    });
                } catch (RejectedExecutionException ignored) {
                }
            }
            default -> {
            }
        }
    }

    private void identify() {
        JsonObject props = new JsonObject();
        props.addProperty("os", "linux");
        props.addProperty("browser", "crashforensics");
        props.addProperty("device", "crashforensics");
        JsonObject d = new JsonObject();
        d.addProperty("token", token);
        d.addProperty("intents", intents);
        d.add("properties", props);
        JsonObject o = new JsonObject();
        o.addProperty("op", 2);
        o.add("d", d);
        send(o);
    }

    private void beat(int gen) {
        synchronized (this) {
            if (gen != generation) return;
        }
        if (!acked) {
            status = "connection stopped answering, reconnecting";
            reconnect(true);
            return;
        }
        acked = false;
        beatNow();
    }

    private void beatNow() {
        JsonObject o = new JsonObject();
        o.addProperty("op", 1);
        Integer s = seq;
        o.add("d", s == null ? JsonNull.INSTANCE : new JsonPrimitive(s));
        send(o);
    }

    private void reconnect(boolean resume) {
        WebSocket w = ws;
        ws = null;
        if (w != null) try {
            w.abort();
        } catch (RuntimeException ignored) {
        }
        retry(resume);
    }

    private void closed(int code, String reason, int gen) {
        synchronized (this) {
            if (gen != generation) return;
        }
        ws = null;
        if (stopped) return;
        switch (code) {
            case 4004 -> {
                status = "the bot token was refused";
                log.accept("Discord: the bot token was refused by the gateway; fix it in the settings");
                stopped = true;
                return;
            }
            case 4014 -> {
                if ((intents & MESSAGE_CONTENT) != 0) {
                    intents &= ~MESSAGE_CONTENT;
                    contentAllowed = false;
                    log.accept("Discord: the Message Content intent is not switched on for the bot (Developer Portal > Bot > Privileged Gateway Intents). Ticket messages cannot be read; buttons and commands still work.");
                    backoffMs = 1000;
                    retry(false);
                    return;
                }
                status = "Discord refused the requested intents";
                stopped = true;
                return;
            }
            case 4010, 4011, 4012, 4013 -> {
                status = "Discord refused the connection (code " + code + ")";
                stopped = true;
                return;
            }
            default -> {
            }
        }
        status = "disconnected (" + code + "), reconnecting";
        log.accept("Discord: the live connection closed (" + code + (reason == null || reason.isBlank() ? "" : ", " + Redactor.clean(reason, 80)) + "); reconnecting");
        retry(code != 4007 && code != 4009 && sessionId != null);
    }

    private final class L implements WebSocket.Listener {
        private final int gen;

        L(int gen) {
            this.gen = gen;
        }

        @Override
        public void onOpen(WebSocket w) {
            synchronized (DiscordGateway.this) {
                if (gen == generation) ws = w;
            }   // before the first message: Discord's hello can come at once
            w.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket w, CharSequence data, boolean last) {
            String done = null;
            synchronized (DiscordGateway.this) {
                if (gen != generation) return null;
                if (frame.length() + data.length() > MAX_FRAME) {
                    frame.setLength(0);
                    w.abort();
                    return null;
                }
                frame.append(data);
                if (last) {
                    done = frame.toString();
                    frame.setLength(0);
                }
            }
            if (done != null) handle(done, gen);
            w.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket w, int code, String reason) {
            closed(code, reason, gen);
            return null;
        }

        @Override
        public void onError(WebSocket w, Throwable error) {
            closed(-1, error.getClass().getSimpleName(), gen);
        }
    }

    /**
     * For tests: feeds one raw gateway message as if it had arrived.
     */
    void receive(String json) {
        handle(json, generation);
    }
}
