package com.fjornlabs.crashforensics.core;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * A Discord bot over the REST API only (no gateway connection): post, edit and delete messages in channels, check the
 * token and channel access.
 * <ul>
 *   <li>Never blocks the caller: requests run one at a time on a daemon thread, at most 50 queued (then dropped).</li>
 *   <li>Own limit of messages per minute, plus Discord's 429 answers (waits retry_after, max 10 s, once).</li>
 *   <li>5 s connect / 10 s request timeouts, no redirects, only https://discord.com.</li>
 *   <li>The token is a secret: never logged, printed or sent anywhere but discord.com.</li>
 * </ul>
 */
public final class DiscordBot {
    /**
     * Discord's API. For local tests only, -Dcrashforensics.discordApi=http://127.0.0.1:PORT is honoured; nothing else is.
     */
    private static final String API = apiBase();

    private static String apiBase() {
        String o = System.getProperty("crashforensics.discordApi", "");
        return o.matches("http://127\\.0\\.0\\.1:\\d{2,5}") ? o : "https://discord.com/api/v10";
    }

    public static final Pattern SNOWFLAKE = Pattern.compile("\\d{15,21}");
    private static final Pattern TOKEN = Pattern.compile("[A-Za-z0-9._-]{50,120}");
    private static final int QUEUE_CAP = 50;

    /**
     * Outcome of one request: ok, Discord's HTTP status (0 = no answer), the answer body (JSON) or an error text.
     */
    public record Result(boolean ok, int status, JsonObject body, String error) {
        public String id() {
            return body != null && body.has("id") ? body.get("id").getAsString() : null;
        }
    }

    private final String token;
    private final int maxPerMinute;
    private final Consumer<String> warn;
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build();
    private final ThreadPoolExecutor exec;
    private final Deque<Long> sentTimes = new ArrayDeque<>();
    private final AtomicInteger sent = new AtomicInteger(), failed = new AtomicInteger(), dropped = new AtomicInteger();
    private volatile String lastError = "";

    private DiscordBot(String token, int maxPerMinute, Consumer<String> warn) {
        this.token = token;
        this.maxPerMinute = Math.max(1, Math.min(30, maxPerMinute));
        this.warn = warn;
        this.exec = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(QUEUE_CAP), r -> {
            Thread t = new Thread(r, "CrashForensics-Discord");
            t.setDaemon(true);
            return t;
        }, new ThreadPoolExecutor.AbortPolicy());
    }

    /**
     * Null if the token is empty or does not look like a bot token.
     */
    public static DiscordBot create(String token, int maxPerMinute, Consumer<String> warn) {
        if (token == null || !TOKEN.matcher(token.strip()).matches()) return null;
        return new DiscordBot(token.strip(), maxPerMinute, warn);
    }

    public static boolean looksLikeToken(String token) {
        return token != null && TOKEN.matcher(token.strip()).matches();
    }

    public String statsLine() {
        return "Discord: " + sent.get() + " sent, " + failed.get() + " failed, " + dropped.get() + " dropped" + (lastError.isEmpty() ? "" : " (last problem: " + lastError + ")");
    }

    public String lastError() {
        return lastError;
    }

    public void close() {
        exec.shutdown();
        fast.shutdown();
    }

    // ---------------------------------------------------------------- requests

    public CompletableFuture<Result> post(String channelId, JsonObject message) {
        return messageCall("POST", channelId, null, message);
    }

    public CompletableFuture<Result> edit(String channelId, String messageId, JsonObject message) {
        return messageCall("PATCH", channelId, messageId, message);
    }

    public CompletableFuture<Result> delete(String channelId, String messageId) {
        return messageCall("DELETE", channelId, messageId, null);
    }

    /**
     * The bot's own user (checks the token). Not rate counted.
     */
    public CompletableFuture<Result> me() {
        return submit("GET", API + "/users/@me", null, false);
    }

    /**
     * A channel's details (checks that the bot can see it). Not rate counted.
     */
    public CompletableFuture<Result> channel(String channelId) {
        if (!SNOWFLAKE.matcher(channelId == null ? "" : channelId).matches())
            return CompletableFuture.completedFuture(new Result(false, 0, null, "not a channel id"));
        return submit("GET", API + "/channels/" + channelId, null, false);
    }

    // ---------------------------------------------------------------- interactions, commands, files (gateway features)

    private final ThreadPoolExecutor fast = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new ArrayBlockingQueue<>(QUEUE_CAP), r -> {
        Thread t = new Thread(r, "CrashForensics-DiscordReplies");
        t.setDaemon(true);
        return t;
    }, new ThreadPoolExecutor.AbortPolicy());
    private static final Pattern INTERACTION_TOKEN = Pattern.compile("[A-Za-z0-9._-]{20,500}");

    /**
     * Answers a button click, form or slash command (must happen within 3 s). Own queue, not counted against the post limit.
     */
    public CompletableFuture<Result> respond(String interactionId, String interactionToken, JsonObject response) {
        if (!SNOWFLAKE.matcher(interactionId == null ? "" : interactionId).matches() || !INTERACTION_TOKEN.matcher(interactionToken == null ? "" : interactionToken).matches())
            return CompletableFuture.completedFuture(new Result(false, 0, null, "bad interaction"));
        return submitFast("POST", API + "/interactions/" + interactionId + "/" + interactionToken + "/callback", response.toString());
    }

    /**
     * Replaces the bot's slash commands in one Discord server (takes effect at once).
     */
    public CompletableFuture<Result> setGuildCommands(String applicationId, String guildId, JsonArray commands) {
        if (!SNOWFLAKE.matcher(applicationId == null ? "" : applicationId).matches() || !SNOWFLAKE.matcher(guildId == null ? "" : guildId).matches())
            return CompletableFuture.completedFuture(new Result(false, 0, null, "bad id"));
        return submitArray("PUT", API + "/applications/" + applicationId + "/guilds/" + guildId + "/commands", commands.toString());
    }

    /**
     * The newest messages of a channel (up to 100), oldest last as Discord returns them.
     */
    public CompletableFuture<JsonArray> recentMessages(String channelId, int limit) {
        CompletableFuture<JsonArray> f = new CompletableFuture<>();
        if (!SNOWFLAKE.matcher(channelId == null ? "" : channelId).matches()) {
            f.complete(new JsonArray());
            return f;
        }
        try {
            fast.execute(() -> {
                try {
                    HttpRequest req = HttpRequest.newBuilder(URI.create(API + "/channels/" + channelId + "/messages?limit=" + Math.max(1, Math.min(100, limit))))
                            .timeout(Duration.ofSeconds(10)).header("Authorization", "Bot " + token).header("User-Agent", "DiscordBot (https://neoforged.net, 1.0) CrashForensics").GET().build();
                    HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    f.complete(r.statusCode() == 200 && r.body().length() < 2_000_000 ? JsonParser.parseString(r.body()).getAsJsonArray() : new JsonArray());
                } catch (Exception e) {
                    f.complete(new JsonArray());
                }
            });
        } catch (RejectedExecutionException e) {
            f.complete(new JsonArray());
        }
        return f;
    }

    /**
     * Downloads a file someone attached in Discord, as text. Only from Discord's own file servers, at most maxBytes; null when
     * it is not reachable, too big or not text. Untrusted content: the caller redacts and size-checks it again.
     */
    public CompletableFuture<String> downloadText(String url, int maxBytes) {
        return downloadBytes(url, maxBytes).thenApply(data -> {
            if (data == null) return null;
            for (int i = 0; i < Math.min(data.length, 4096); i++)
                if (data[i] == 0) return null;   // binary
            return new String(data, StandardCharsets.UTF_8);
        });
    }

    /**
     * Downloads a Discord attachment (only from Discord's own file servers). Null when it is not there, too large or the
     * address is not Discord's.
     */
    public CompletableFuture<byte[]> downloadBytes(String url, int maxBytes) {
        CompletableFuture<byte[]> f = new CompletableFuture<>();
        URI u;
        try {
            u = URI.create(url);
        } catch (RuntimeException e) {
            f.complete(null);
            return f;
        }
        String host = u.getHost() == null ? "" : u.getHost();
        if (!"https".equals(u.getScheme()) || !(host.equals("cdn.discordapp.com") || host.equals("media.discordapp.net"))) {
            f.complete(null);
            return f;
        }
        try {
            fast.execute(() -> {
                try {
                    HttpRequest req = HttpRequest.newBuilder(u).timeout(Duration.ofSeconds(20)).header("User-Agent", "CrashForensics").GET().build();
                    HttpResponse<InputStream> r = http.send(req, HttpResponse.BodyHandlers.ofInputStream());
                    try (InputStream in = r.body()) {
                        if (r.statusCode() != 200) {
                            f.complete(null);
                            return;
                        }
                        byte[] data = in.readNBytes(maxBytes + 1);
                        f.complete(data.length > maxBytes ? null : data);
                    }
                } catch (Exception e) {
                    f.complete(null);
                }
            });
        } catch (RejectedExecutionException e) {
            f.complete(null);
        }
        return f;
    }

    private CompletableFuture<Result> submitFast(String method, String url, String body) {
        CompletableFuture<Result> f = new CompletableFuture<>();
        try {
            fast.execute(() -> f.complete(run(method, url, body, false)));
        } catch (RejectedExecutionException e) {
            f.complete(new Result(false, 0, null, "too many queued Discord replies"));
        }
        return f;
    }

    /**
     * Like submit, for calls whose answer is a JSON array (the body is then left out of the result).
     */
    private CompletableFuture<Result> submitArray(String method, String url, String body) {
        CompletableFuture<Result> f = new CompletableFuture<>();
        try {
            fast.execute(() -> {
                try {
                    HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(15)).header("Authorization", "Bot " + token)
                            .header("User-Agent", "DiscordBot (https://neoforged.net, 1.0) CrashForensics").header("Content-Type", "application/json; charset=utf-8")
                            .method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8)).build();
                    HttpResponse<String> r = http.send(req, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                    f.complete(r.statusCode() / 100 == 2 ? new Result(true, r.statusCode(), null, "") : new Result(false, r.statusCode(), parse(r.body()), explain(r.statusCode(), parse(r.body()))));
                } catch (Exception e) {
                    f.complete(new Result(false, 0, null, "could not reach Discord"));
                }
            });
        } catch (RejectedExecutionException e) {
            f.complete(new Result(false, 0, null, "too many queued Discord replies"));
        }
        return f;
    }

    private CompletableFuture<Result> messageCall(String method, String channelId, String messageId, JsonObject message) {
        if (!SNOWFLAKE.matcher(channelId == null ? "" : channelId).matches())
            return CompletableFuture.completedFuture(new Result(false, 0, null, "not a channel id"));
        if (messageId != null && !SNOWFLAKE.matcher(messageId).matches())
            return CompletableFuture.completedFuture(new Result(false, 0, null, "not a message id"));
        String url = API + "/channels/" + channelId + "/messages" + (messageId == null ? "" : "/" + messageId);
        return submit(method, url, message == null ? null : message.toString(), method.equals("POST"));
    }

    private CompletableFuture<Result> submit(String method, String url, String body, boolean counted) {
        CompletableFuture<Result> f = new CompletableFuture<>();
        try {
            exec.execute(() -> f.complete(run(method, url, body, counted)));
        } catch (RejectedExecutionException e) {
            dropped.incrementAndGet();
            f.complete(new Result(false, 0, null, "too many queued Discord requests"));
        }
        return f;
    }

    private Result run(String method, String url, String body, boolean counted) {
        if (counted) {
            long now = System.currentTimeMillis();
            while (!sentTimes.isEmpty() && now - sentTimes.peekFirst() > 60_000) sentTimes.pollFirst();
            if (sentTimes.size() >= maxPerMinute) {
                dropped.incrementAndGet();
                return new Result(false, 0, null, "own limit of " + maxPerMinute + " messages per minute reached");
            }
            sentTimes.addLast(now);
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10))
                        .header("Authorization", "Bot " + token)
                        .header("User-Agent", "DiscordBot (https://neoforged.net, 1.0) CrashForensics");
                if (body != null)
                    b.header("Content-Type", "application/json; charset=utf-8").method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
                else b.method(method, HttpRequest.BodyPublishers.noBody());
                HttpResponse<String> r = http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                JsonObject json = parse(r.body());
                if (r.statusCode() == 429 && attempt == 0) {
                    double wait = json != null && json.has("retry_after") ? json.get("retry_after").getAsDouble() : 1;
                    if (wait <= 10) {
                        Thread.sleep((long) (wait * 1000) + 100);
                        continue;
                    }
                }
                if (r.statusCode() / 100 == 2) {
                    if (counted || method.equals("PATCH")) sent.incrementAndGet();
                    return new Result(true, r.statusCode(), json, "");
                }
                failed.incrementAndGet();
                String why = explain(r.statusCode(), json);
                lastError = why;
                warn.accept("Discord: " + why);
                return new Result(false, r.statusCode(), json, why);
            } catch (IOException e) {
                failed.incrementAndGet();
                lastError = "could not reach Discord (" + e.getClass().getSimpleName() + ")";
                return new Result(false, 0, null, lastError);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return new Result(false, 0, null, "interrupted");
            } catch (RuntimeException e) {
                failed.incrementAndGet();
                lastError = "request failed (" + e.getClass().getSimpleName() + ")";
                return new Result(false, 0, null, lastError);
            }
        }
        return new Result(false, 429, null, "rate limited by Discord");
    }

    private static String explain(int status, JsonObject json) {
        String msg = json != null && json.has("message") ? Redactor.clean(json.get("message").getAsString(), 120) : "";
        return switch (status) {
            case 401 -> "the bot token is wrong (HTTP 401)";
            case 403 ->
                    "the bot may not do that in this channel: give it View Channel, Send Messages and Embed Links (HTTP 403)";
            case 404 -> "channel or message not found (HTTP 404)";
            case 429 -> "rate limited by Discord (HTTP 429)";
            default -> "Discord answered HTTP " + status + (msg.isEmpty() ? "" : ": " + msg);
        };
    }

    private static JsonObject parse(String s) {
        try {
            return s == null || s.isBlank() ? null : JsonParser.parseString(s).getAsJsonObject();
        } catch (RuntimeException e) {
            return null;
        }
    }
}
