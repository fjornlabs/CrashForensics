package com.fjornlabs.crashforensics.client;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.function.Consumer;

/**
 * config/crashforensics-client.json on the player's computer (the pack can ship it pre-filled). Nothing is ever uploaded
 * unless uploadEnabled is true AND apiUrl and uploadToken are filled in.
 */
public final class ClientConfig {
    public boolean uploadEnabled = true;           // master switch; the pack maker turns it on and discloses it to players
    public String apiUrl = "";                      // the server's panel address, e.g. https://panel.example.com:8765
    public String uploadToken = "";                 // "uploadToken" from the server's crash-forensics/tokens.json
    public int maxUploadKb = 3000;                  // total text sent per crash (the server's own limit is clientUploadMaxKb)
    public boolean uploadWithoutCrashFile = true;   // also send the log when the game just disappeared (killed, no crash report or hs_err file)
    public boolean includeServerAddress = true;     // tell the server which server address the game was connected to
    public boolean showChatMessage = true;          // after joining a server, tell the player what was sent
    public boolean useHelperProcess = true;         // start a tiny separate process that sends the report right after the game dies (like Crash Assistant)
    public boolean uploadOnDisconnect = true;       // when the connection to the server breaks (server crash, timeout), send the log of that session too
    public int actionMinutes = 5;                   // keybinds pressed and screens opened in the last minutes, sent with a crash or bug report; 0 = off

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();

    public static ClientConfig loadOrCreate(Path file, Consumer<String> warn) {
        ClientConfig c = new ClientConfig();
        try {
            if (Files.isRegularFile(file) && Files.size(file) < 100_000) {
                JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
                if (o.get("options") instanceof JsonObject opt) for (var e : opt.entrySet())
                    if (!o.has(e.getKey())) o.add(e.getKey(), e.getValue());   // settings may sit in "options"
                c.uploadEnabled = bool(o, "uploadEnabled", c.uploadEnabled);
                c.apiUrl = str(o, "apiUrl", c.apiUrl).strip();
                c.uploadToken = str(o, "uploadToken", c.uploadToken).strip();
                c.maxUploadKb = Math.max(64, Math.min(16000, num(o, "maxUploadKb", c.maxUploadKb)));
                c.uploadWithoutCrashFile = bool(o, "uploadWithoutCrashFile", c.uploadWithoutCrashFile);
                c.includeServerAddress = bool(o, "includeServerAddress", c.includeServerAddress);
                c.showChatMessage = bool(o, "showChatMessage", c.showChatMessage);
                c.useHelperProcess = bool(o, "useHelperProcess", c.useHelperProcess);
                c.uploadOnDisconnect = bool(o, "uploadOnDisconnect", c.uploadOnDisconnect);
                c.actionMinutes = Math.max(0, Math.min(30, num(o, "actionMinutes", c.actionMinutes)));
            } else if (!Files.exists(file)) {
                Files.createDirectories(file.toAbsolutePath().getParent());
                Files.writeString(file, c.toJson(), StandardCharsets.UTF_8);
            }
        } catch (IOException | RuntimeException e) {
            warn.accept("client config could not be read, uploads stay off: " + e.getClass().getSimpleName());
            c = new ClientConfig();
        }
        return c;
    }

    /**
     * Writes the config back (used when the player ticks "send future reports automatically").
     */
    public boolean save(Path file) {
        try {
            Files.writeString(file, toJson(), StandardCharsets.UTF_8);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /**
     * The file as written: the three settings that matter first, the rest under "options".
     */
    public String toJson() {
        JsonObject o = new JsonObject();
        o.addProperty("_about", "CrashForensics client companion. Fill in apiUrl and uploadToken (your server owner gives you both) and set uploadEnabled to true. Keys starting with _ are notes.");
        o.addProperty("uploadEnabled", uploadEnabled);
        o.addProperty("apiUrl", apiUrl);
        o.addProperty("uploadToken", uploadToken);
        JsonObject opt = new JsonObject();
        opt.addProperty("_about", "showChatMessage = tell the player in chat what was sent. useHelperProcess = a tiny separate program sends the report right after the game dies. uploadWithoutCrashFile = also send when the game was killed and left no crash report. includeServerAddress = tell the staff which server you were on. maxUploadKb = size limit of one report. uploadOnDisconnect = when the connection to the server breaks (the server crashed, a timeout), send this session's log; the server keeps it only with a matching incident. Reports that cannot be sent because the server is down wait in crash-forensics-client/queue and go out later. actionMinutes = how many minutes of keybinds pressed and screens opened (no other keys, never typed text) go with a crash, lost connection or bug report; 0 = off.");
        opt.addProperty("showChatMessage", showChatMessage);
        opt.addProperty("useHelperProcess", useHelperProcess);
        opt.addProperty("uploadWithoutCrashFile", uploadWithoutCrashFile);
        opt.addProperty("includeServerAddress", includeServerAddress);
        opt.addProperty("maxUploadKb", maxUploadKb);
        opt.addProperty("uploadOnDisconnect", uploadOnDisconnect);
        opt.addProperty("actionMinutes", actionMinutes);
        o.add("options", opt);
        return GSON.toJson(o) + "\n";
    }

    /**
     * True only when everything needed is present.
     */
    public boolean ready() {
        return uploadEnabled && !apiUrl.isBlank() && !uploadToken.isBlank();
    }

    private static boolean bool(JsonObject o, String k, boolean d) {
        try {
            return o.get(k).getAsBoolean();
        } catch (RuntimeException e) {
            return d;
        }
    }

    private static int num(JsonObject o, String k, int d) {
        try {
            return o.get(k).getAsInt();
        } catch (RuntimeException e) {
            return d;
        }
    }

    private static String str(JsonObject o, String k, String d) {
        try {
            return o.get(k).getAsString();
        } catch (RuntimeException e) {
            return d;
        }
    }
}
