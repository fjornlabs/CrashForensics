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
import java.util.List;

/** Sends one crash upload to the server's panel API. Blocking; call it from a background thread. No Minecraft classes. */
public final class UploadClient {
    public record Result(boolean ok, int status, String message) {}

    private UploadClient() {}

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

    /** Sends the list of installed mods ("id version") so the server can compare it with its own. */
    public static Result uploadMods(ClientConfig cfg, String playerName, String uuid, List<String> mods) {
        String url = modsEndpoint(cfg.apiUrl);
        if (!url.startsWith("http://") && !url.startsWith("https://")) return new Result(false, 0, "apiUrl must start with http:// or https://");
        JsonObject o = new JsonObject();
        o.addProperty("schema", 1);
        JsonObject p = new JsonObject();
        p.addProperty("name", playerName);
        if (uuid != null && !uuid.isEmpty()) p.addProperty("uuid", uuid);
        o.add("player", p);
        JsonArray a = new JsonArray();
        for (String m : mods) a.add(m);
        o.add("mods", a);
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
        String url = endpoint(cfg.apiUrl);
        if (!url.startsWith("http://") && !url.startsWith("https://")) return new Result(false, 0, "apiUrl must start with http:// or https://");
        JsonObject o = new JsonObject();
        o.addProperty("schema", 1);
        JsonObject p = new JsonObject();
        p.addProperty("name", playerName);
        if (uuid != null && !uuid.isEmpty()) p.addProperty("uuid", uuid);
        o.add("player", p);
        o.addProperty("crashTimeMs", crashTimeMs);
        if (cfg.includeServerAddress && server != null && !server.isEmpty()) o.addProperty("server", server);
        JsonArray fs = new JsonArray();
        for (CrashCollector.File f : files) {
            JsonObject j = new JsonObject();
            j.addProperty("name", f.name()); j.addProperty("kind", f.kind()); j.addProperty("text", f.text());
            fs.add(j);
        }
        o.add("files", fs);
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(60))
                    .header("Content-Type", "application/json")
                    .header("X-Upload-Token", cfg.uploadToken)
                    .POST(HttpRequest.BodyPublishers.ofString(o.toString(), StandardCharsets.UTF_8)).build();
            HttpClient c = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(15)).build();
            HttpResponse<String> r = c.send(req, HttpResponse.BodyHandlers.ofString());
            String msg = "";
            try { msg = JsonParser.parseString(r.body()).getAsJsonObject().get("message").getAsString(); } catch (RuntimeException ignored) { }
            return new Result(r.statusCode() == 200, r.statusCode(), msg.isEmpty() ? "HTTP " + r.statusCode() : msg);
        } catch (IOException e) {
            return new Result(false, 0, "could not reach the server (" + e.getClass().getSimpleName() + ")");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new Result(false, 0, "interrupted");
        } catch (RuntimeException e) {
            return new Result(false, 0, "bad apiUrl");
        }
    }
}
