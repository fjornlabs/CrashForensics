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
 * crash-forensics/tokens.json: the shared panel token and the companion upload token in one file.
 *   { "panelToken": "...", "uploadToken": "..." }
 * A missing or weak token is replaced (the other one is kept). On first start the old panel-token.txt and
 * upload-token.txt are imported (their values are kept) and then deleted.
 */
public final class TokenFile {
    public record Tokens(String panel, String upload) {}

    private static final Pattern STRONG = Pattern.compile("[A-Za-z0-9_-]{32,200}");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private TokenFile() {}

    public static Tokens loadOrCreate(Path file, Consumer<String> log) throws IOException {
        Path dir = file.toAbsolutePath().getParent();
        Path legacyPanel = dir.resolve("panel-token.txt"), legacyUpload = dir.resolve("upload-token.txt");
        String panel = null, upload = null;
        boolean imported = false;
        if (Files.isRegularFile(file)) {
            try {
                JsonObject o = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
                panel = get(o, "panelToken");
                upload = get(o, "uploadToken");
            } catch (RuntimeException e) {
                log.accept("tokens.json could not be read (" + e.getClass().getSimpleName() + "); new tokens will be created");
            }
        } else {
            String p = readLegacy(legacyPanel), u = readLegacy(legacyUpload);
            if (p != null || u != null) { panel = p; upload = u; imported = true; }
        }
        boolean changed = imported || !Files.isRegularFile(file);
        if (panel == null) { panel = fresh(); changed = true; }
        if (upload == null) { upload = fresh(); changed = true; }
        if (changed) {
            write(file, panel, upload);
            if (imported) {
                try { Files.deleteIfExists(legacyPanel); Files.deleteIfExists(legacyUpload); } catch (IOException ignored) { }
                log.accept("tokens moved into tokens.json (panel-token.txt and upload-token.txt were removed)");
            }
        }
        return new Tokens(panel, upload);
    }

    private static String get(JsonObject o, String k) {
        try { String t = o.get(k).getAsString().strip(); return STRONG.matcher(t).matches() ? t : null; } catch (RuntimeException e) { return null; }
    }

    private static String readLegacy(Path p) {
        try {
            if (!Files.isRegularFile(p)) return null;
            String t = Files.readString(p, StandardCharsets.UTF_8).strip();
            return STRONG.matcher(t).matches() ? t : null;
        } catch (IOException e) {
            return null;
        }
    }

    private static String fresh() {
        byte[] raw = new byte[32];
        new SecureRandom().nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private static void write(Path file, String panel, String upload) throws IOException {
        JsonObject o = new JsonObject();
        o.addProperty("panelToken", panel);
        o.addProperty("uploadToken", upload);
        Files.createDirectories(file.toAbsolutePath().getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.writeString(tmp, GSON.toJson(o) + "\n", StandardCharsets.UTF_8);
        try { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------")); } catch (UnsupportedOperationException | IOException ignored) { }
        try { Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
        catch (AtomicMoveNotSupportedException e) { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING); }
    }
}
