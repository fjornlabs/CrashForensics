package com.fjornlabs.crashforensics.panel;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * crash-forensics/tokens.json: the shared panel token, the admin token and the companion upload token in one file.
 * { "panelToken": "...", "adminToken": "...", "uploadToken": "..." }
 * A missing or weak token is replaced (the others are kept), so deleting one from the file and restarting makes a new one.
 * The admin token signs in to the panel with admin rights; it is never shown in the panel or the log.
 */
public final class TokenFile {
    public record Tokens(String panel, String upload, String admin) {
    }

    private static final Pattern STRONG = Pattern.compile("[A-Za-z0-9_-]{32,200}");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private TokenFile() {
    }

    public static Tokens loadOrCreate(Path file, Consumer<String> log) throws IOException {
        String panel = null, upload = null, admin = null;
        if (Files.isRegularFile(file)) {
            try {
                JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
                panel = get(o, "panelToken");
                upload = get(o, "uploadToken");
                admin = get(o, "adminToken");
            } catch (RuntimeException e) {
                log.accept("tokens.json could not be read (" + e.getClass().getSimpleName() + "); new tokens will be created");
            }
        }
        boolean changed = !Files.isRegularFile(file);
        if (panel == null) {
            panel = fresh();
            changed = true;
        }
        if (upload == null) {
            upload = fresh();
            changed = true;
        }
        if (admin == null) {
            admin = fresh();
            changed = true;
        }
        if (changed) write(file, panel, upload, admin);
        return new Tokens(panel, upload, admin);
    }

    private static String get(JsonObject o, String k) {
        try {
            String t = o.get(k).getAsString().strip();
            return STRONG.matcher(t).matches() ? t : null;
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String fresh() {
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private static void write(Path file, String panel, String upload, String admin) throws IOException {
        JsonObject o = new JsonObject();
        o.addProperty("panelToken", panel);
        o.addProperty("adminToken", admin);
        o.addProperty("uploadToken", upload);
        Files.createDirectories(file.toAbsolutePath().getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, GSON.toJson(o) + "\n", StandardCharsets.UTF_8);
        try {
            Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
        }
        try {
            Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
