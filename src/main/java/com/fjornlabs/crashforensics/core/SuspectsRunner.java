package com.fjornlabs.crashforensics.core;

import com.fjornlabs.crashforensics.incident.IncidentStore;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * Reads the incident.json inside each folder of crash-forensics/incidents and controls.jsonl, runs the {@link Correlator}, and writes
 * suspects.json next to them. Runs on the writer thread (never the server thread).
 */
public final class SuspectsRunner {
    private static final int MAX_FILES = 1_000;
    private static final long MAX_FILE_BYTES = 1_048_576;

    private SuspectsRunner() {
    }

    /**
     * Everything one run produced; the views and report are for building other outputs (HTML, alerts).
     */
    public record Result(JsonObject report, List<IncidentView> views) {
    }

    public static Result runFull(Path root, ForensicsConfig cfg, long nowMs, Consumer<String> warn) {
        List<IncidentView> views = new ArrayList<>();
        int unreadable = 0;
        Path dir = root.resolve("incidents");
        if (Files.isDirectory(dir)) {
            try (Stream<Path> s = Files.list(dir)) {
                List<Path> folders = s.filter(Files::isDirectory).filter(f -> IncidentStore.validId(f.getFileName().toString())).sorted().toList();
                for (Path folder : folders.subList(Math.max(0, folders.size() - MAX_FILES), folders.size())) {
                    Path f = folder.resolve("incident.json");
                    if (!Files.isRegularFile(f)) continue;
                    try {
                        if (Files.size(f) > MAX_FILE_BYTES) {
                            unreadable++;
                            continue;
                        }
                        JsonElement e = JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8));
                        IncidentView v = e.isJsonObject() ? IncidentView.parse(folder.getFileName().toString(), e.getAsJsonObject()) : null;
                        if (v == null) unreadable++;
                        else views.add(v);
                    } catch (IOException | RuntimeException ex) {
                        unreadable++;
                    }
                }
            } catch (IOException e) {
                warn.accept("could not list " + dir + ": " + e.getMessage());
            }
        }
        List<JsonObject> controls = ControlStore.readAll(root.resolve("controls.jsonl"));
        Correlator.Params params = Correlator.Params.defaults().with(cfg.suspectMinPlayers, cfg.suspectWindowDays);
        // player bug reports are not crashes: they never count for chunk alerts
        JsonObject report = Correlator.analyze(views.stream().filter(v -> !"report".equals(v.category())).toList(), controls, params, nowMs, unreadable);
        try {
            writeAtomic(root.resolve("suspects.json"), new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(report) + "\n");
            Files.deleteIfExists(root.resolve("suspects.txt"));   // old build wrote this too; the panel replaced it
        } catch (IOException e) {
            warn.accept("could not write suspects files: " + e.getMessage());
        }
        return new Result(report, views);
    }

    public static void writeAtomic(Path dst, String content) throws IOException {
        Files.createDirectories(dst.getParent());
        Path tmp = dst.resolveSibling(dst.getFileName() + ".tmp");
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        replace(tmp, dst);
    }

    /**
     * Like writeAtomic, for files that hold a secret (bot token, API key): only the owner can read them, from the first byte on.
     */
    public static void writePrivate(Path dst, String content) throws IOException {
        Files.createDirectories(dst.getParent());
        Path tmp = dst.resolveSibling(dst.getFileName() + ".tmp");
        Files.deleteIfExists(tmp);
        Files.createFile(tmp);
        ownerOnly(tmp);
        Files.writeString(tmp, content, StandardCharsets.UTF_8);
        replace(tmp, dst);
    }

    /**
     * Takes away everyone else's access to a file. Does nothing on Windows, where the folder's rights apply.
     */
    public static void ownerOnly(Path file) {
        try {
            if (Files.isRegularFile(file)) Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException | IOException ignored) {
        }
    }

    private static void replace(Path tmp, Path dst) throws IOException {
        try {
            Files.move(tmp, dst, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(tmp, dst, StandardCopyOption.REPLACE_EXISTING);
        }
    }
}
