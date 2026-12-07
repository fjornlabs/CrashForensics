package com.fjornlabs.crashforensics.client;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.ZoneId;
import java.util.Base64;
import java.util.List;

/**
 * Sends one crash upload to the server's panel API. Blocking; call it from a background thread.
 */
public final class UploadClient {
    /**
     * code = the incident ID the server gave this report ("" if none).
     */
    public record Result(boolean ok, int status, String message, String code) {
        public Result(boolean ok, int status, String message) {
            this(ok, status, message, "");
        }
    }

    private UploadClient() {
    }

    public static String endpoint(String apiUrl) {
        String u = apiUrl.strip();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        if (!u.endsWith("/api/client-upload")) u = u + "/api/client-upload";
        return u;
    }

    public static String modsEndpoint(String apiUrl) {
        String u = apiUrl.strip();
        while (u.endsWith("/")) u = u.substring(0, u.length() - 1);
        if (u.endsWith("/api/client-upload")) u = u.substring(0, u.length() - "/api/client-upload".length());
        return u + "/api/client-mods";
    }

    /** Where a log staff asked for goes (with the one-time request code). */
    public static String askedLogEndpoint(String apiUrl) {
        return modsEndpoint(apiUrl).replaceFirst("/api/client-mods$", "/api/client-asked-log");
    }

    public static String reportEndpoint(String apiUrl) {
        return modsEndpoint(apiUrl).replaceFirst("/api/client-mods$", "/api/client-report");
    }

    /**
     * Sends a bug report from the in-game window: the player's text, optionally their latest.log (already redacted by the
     * caller) and up to 3 pictures they chose (PNG or JPEG bytes). Returns the incident ID the server gave it.
     */
    public static Result uploadReport(ClientConfig cfg, String playerName, String uuid, String text, String latestLog, List<byte[]> images) {
        return uploadReport(cfg, playerName, uuid, text, latestLog, images, List.of());
    }

    /** A text file the player added to a bug report: kind is "log" or "other". */
    public record ReportFile(String name, String kind, String text) {
    }

    public static Result uploadReport(ClientConfig cfg, String playerName, String uuid, String text, String latestLog, List<byte[]> images, List<ReportFile> extra) {
        String url = reportEndpoint(cfg.apiUrl);
        if (!url.startsWith("http://") && !url.startsWith("https://"))
            return new Result(false, 0, "apiUrl must start with http:// or https://");
        JsonObject o = new JsonObject();
        o.addProperty("schema", 1);
        JsonObject p = new JsonObject();
        p.addProperty("name", playerName);
        if (uuid != null && !uuid.isEmpty()) p.addProperty("uuid", uuid);
        o.add("player", p);
        o.addProperty("text", text);
        JsonArray fs = new JsonArray();
        if (latestLog != null && !latestLog.isBlank()) {
            JsonObject j = new JsonObject();
            j.addProperty("name", "latest.log");
            j.addProperty("kind", "log");
            j.addProperty("text", latestLog);
            fs.add(j);
        }
        if (extra != null) for (ReportFile f : extra) {
            JsonObject j = new JsonObject();
            j.addProperty("name", f.name());
            j.addProperty("kind", f.kind());
            j.addProperty("text", f.text());
            fs.add(j);
        }
        o.add("files", fs);
        JsonArray imgs = new JsonArray();
        if (images != null) for (byte[] img : images) {
            JsonObject j = new JsonObject();
            j.addProperty("data", Base64.getEncoder().encodeToString(img));
            imgs.add(j);
        }
        if (!imgs.isEmpty()) o.add("images", imgs);
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "application/json").header("X-Upload-Token", cfg.uploadToken)
                    .POST(HttpRequest.BodyPublishers.ofString(o.toString(), StandardCharsets.UTF_8)).build();
            HttpResponse<String> r = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build().send(req, HttpResponse.BodyHandlers.ofString());
            String msg = "", code = "";
            try {
                JsonObject b = JsonParser.parseString(r.body()).getAsJsonObject();
                if (b.has("message")) msg = b.get("message").getAsString();
                if (b.has("code") && b.get("code").getAsString().matches("CF-[0-9A-Z]{6}"))
                    code = b.get("code").getAsString();
            } catch (RuntimeException ignored) {
            }
            return new Result(r.statusCode() == 200, r.statusCode(), msg.isEmpty() ? "HTTP " + r.statusCode() : msg, code);
        } catch (IOException e) {
            return new Result(false, 0, "could not reach the server (" + e.getClass().getSimpleName() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(false, 0, "interrupted");
        } catch (RuntimeException e) {
            return new Result(false, 0, "bad apiUrl");
        }
    }

    /**
     * Sends the list of installed mods ("id version") so the server can compare it with its own.
     */
    public static Result uploadMods(ClientConfig cfg, String playerName, String uuid, List<String> mods, JsonObject env) {
        String url = modsEndpoint(cfg.apiUrl);
        if (!url.startsWith("http://") && !url.startsWith("https://"))
            return new Result(false, 0, "apiUrl must start with http:// or https://");
        JsonObject o = new JsonObject();
        o.addProperty("schema", 1);
        JsonObject p = new JsonObject();
        p.addProperty("name", playerName);
        if (uuid != null && !uuid.isEmpty()) p.addProperty("uuid", uuid);
        o.add("player", p);
        JsonArray a = new JsonArray();
        for (String m : mods) a.add(m);
        o.add("mods", a);
        if (env != null && env.size() > 0) o.add("env", env);
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json").header("X-Upload-Token", cfg.uploadToken)
                    .POST(HttpRequest.BodyPublishers.ofString(o.toString(), StandardCharsets.UTF_8)).build();
            HttpResponse<String> r = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build().send(req, HttpResponse.BodyHandlers.ofString());
            return new Result(r.statusCode() == 200, r.statusCode(), "HTTP " + r.statusCode());
        } catch (IOException e) {
            return new Result(false, 0, "could not reach the server (" + e.getClass().getSimpleName() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(false, 0, "interrupted");
        } catch (RuntimeException e) {
            return new Result(false, 0, "bad apiUrl");
        }
    }

    public static Result upload(ClientConfig cfg, String playerName, String uuid, long crashTimeMs, String server, List<CrashCollector.File> files) {
        return send(cfg, endpoint(cfg.apiUrl), body(cfg, playerName, uuid, crashTimeMs, server, files));
    }

    /**
     * True for failures worth trying again later (server not reachable, busy, rate limit, server error): then the upload is queued.
     */
    public static boolean transientFailure(int status) {
        return status == 0 || status == 408 || status == 429 || status == 503 || status >= 500;
    }

    /**
     * The crash upload body (see ClientUploads on the server). kind "crash"; a disconnect upload adds kind, reason and sessionStartMs.
     */
    public static JsonObject body(ClientConfig cfg, String playerName, String uuid, long crashTimeMs, String server, List<CrashCollector.File> files) {
        JsonObject o = new JsonObject();
        o.addProperty("schema", 1);
        JsonObject p = new JsonObject();
        p.addProperty("name", playerName);
        if (uuid != null && !uuid.isEmpty()) p.addProperty("uuid", uuid);
        o.add("player", p);
        o.addProperty("crashTimeMs", crashTimeMs);
        try {
            o.addProperty("timeZone", ZoneId.systemDefault().getId());
        } catch (RuntimeException ignored) {
        }   // for the server's timeline
        if (cfg.includeServerAddress && server != null && !server.isEmpty()) o.addProperty("server", server);
        JsonArray fs = new JsonArray();
        for (CrashCollector.File f : files) {
            JsonObject j = new JsonObject();
            j.addProperty("name", f.name());
            j.addProperty("kind", f.kind());
            j.addProperty("text", f.text());
            fs.add(j);
        }
        o.add("files", fs);
        return o;
    }

    /**
     * Posts a body (adding this computer's clock, so the server can correct a wrong clock).
     */
    public static Result send(ClientConfig cfg, String url, JsonObject body) {
        if (!url.startsWith("http://") && !url.startsWith("https://"))
            return new Result(false, 400, "apiUrl must start with http:// or https://");
        JsonObject o = body.deepCopy();
        o.addProperty("clientNowMs", System.currentTimeMillis());
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "application/json")
                    .header("X-Upload-Token", cfg.uploadToken)
                    .POST(HttpRequest.BodyPublishers.ofString(o.toString(), StandardCharsets.UTF_8)).build();
            HttpClient c = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
            HttpResponse<String> r = c.send(req, HttpResponse.BodyHandlers.ofString());
            String msg = "", code = "";
            try {
                JsonObject b = JsonParser.parseString(r.body()).getAsJsonObject();
                if (b.has("message")) msg = b.get("message").getAsString();
                if (b.has("code") && b.get("code").getAsString().matches("CF-[0-9A-Z]{6}"))
                    code = b.get("code").getAsString();
            } catch (RuntimeException ignored) {
            }
            return new Result(r.statusCode() == 200, r.statusCode(), msg.isEmpty() ? "HTTP " + r.statusCode() : msg, code);
        } catch (IOException e) {
            return new Result(false, 0, "could not reach the server (" + e.getClass().getSimpleName() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(false, 0, "interrupted");
        } catch (RuntimeException e) {
            return new Result(false, 400, "bad apiUrl");
        }
    }
}
