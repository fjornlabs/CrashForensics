package com.fjornlabs.crashforensics.client;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/**
 * Sends the installed mod list to the server once per change (so a failed join can be explained by comparing it with the
 * server's list). Reads the list from session-info.json, which the game wrote at startup. Never throws. No Minecraft classes.
 */
public final class ModListUpload {
    private ModListUpload() {}

    /** @return true if a list was sent now. */
    public static boolean run(ClientConfig cfg, Path stateDir, String playerName, String uuid, Consumer<String> log) {
        try {
            if (!cfg.ready()) return false;
            Path info = stateDir.resolve(SessionReport.FILE);
            if (!Files.isRegularFile(info) || Files.size(info) > 2_000_000) return false;
            JsonObject o = JsonParser.parseString(Files.readString(info, StandardCharsets.UTF_8)).getAsJsonObject();
            List<String> mods = new ArrayList<>();
            if (o.get("mods") instanceof com.google.gson.JsonArray a) for (JsonElement e : a) mods.add(e.getAsString());
            if (mods.isEmpty()) return false;
            String hash = sha256(String.join("\n", mods) + "|" + playerName);
            Path sent = stateDir.resolve("mods-sent.txt");
            if (Files.isRegularFile(sent) && Files.readString(sent, StandardCharsets.UTF_8).strip().equals(hash)) return false;
            UploadClient.Result r = UploadClient.uploadMods(cfg, playerName, uuid, mods);
            if (r.ok()) { Files.writeString(sent, hash + "\n", StandardCharsets.UTF_8); log.accept("mod list sent to the server (" + mods.size() + " mods)"); return true; }
            log.accept("mod list could not be sent: " + r.message());
        } catch (IOException | RuntimeException | java.security.NoSuchAlgorithmException e) {
            log.accept("mod list skipped: " + e.getClass().getSimpleName());
        }
        return false;
    }

    private static String sha256(String s) throws java.security.NoSuchAlgorithmException {
        StringBuilder sb = new StringBuilder();
        for (byte b : MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))) sb.append(String.format("%02x", b));
        return sb.toString();
    }
}
