package com.fjornlabs.crashforensics.core;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.BufferedReader;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/**
 * Linked Minecraft and Discord accounts from Simple Discord Link (SDLink), when that mod is installed; never required.
 * Asks SDLink's own API (MinecraftAccount.fromDiscordId) by reflection, so this mod does not depend on it, and falls back
 * to reading its account file (sdlinkstorage/verifiedaccounts.json, one JSON entry per line; encrypted lines are skipped).
 * The file is read at most once a minute. Read-only: nothing is ever written to SDLink.
 */
public final class SdLinkAccounts {
    /**
     * A linked account: the player's UUID and name, and the Discord user id.
     */
    public record Account(String uuid, String name, String discordId) {
    }

    private static final String API = "com.hypherionmc.sdlink.api.accounts.MinecraftAccount";
    private final Path gameDir;
    private Map<String, Account> byDiscord = Map.of(), byUuid = Map.of();
    private long readAt;

    public SdLinkAccounts(Path gameDir) {
        this.gameDir = gameDir;
    }

    /**
     * True when SDLink seems to be installed (its API class or its account file exists).
     */
    public boolean available() {
        return apiClass() != null || Files.isRegularFile(file());
    }

    public Account forDiscord(String discordId) {
        if (discordId == null || !DiscordBot.SNOWFLAKE.matcher(discordId).matches()) return null;
        Account viaApi = fromApi(discordId);
        if (viaApi != null) return viaApi;
        return snapshot().get(discordId);
    }

    private synchronized Map<String, Account> snapshot() {
        refresh();
        return byDiscord;
    }

    private Path file() {
        return gameDir.resolve("sdlinkstorage").resolve("verifiedaccounts.json");
    }

    private void refresh() {
        long now = System.currentTimeMillis();
        if (now - readAt < 60_000) return;
        readAt = now;
        Path f = file();
        Map<String, Account> d = new HashMap<>(), u = new HashMap<>();
        try {
            if (Files.isRegularFile(f) && Files.size(f) < 20_000_000) {
                try (BufferedReader r = Files.newBufferedReader(f, StandardCharsets.UTF_8)) {
                    String line;
                    int n = 0;
                    while ((line = r.readLine()) != null && n++ < 200_000) {
                        line = line.strip();
                        if (!line.startsWith("{") || line.contains("schemaVersion")) continue;
                        try {
                            JsonObject o = JsonParser.parseString(line).getAsJsonObject();
                            String disc = o.has("discordID") && !o.get("discordID").isJsonNull() ? o.get("discordID").getAsString() : "";
                            String uuid = o.has("uuid") && !o.get("uuid").isJsonNull() ? o.get("uuid").getAsString() : "";
                            String name = o.has("inGameName") && !o.get("inGameName").isJsonNull() && !o.get("inGameName").getAsString().isBlank() ? o.get("inGameName").getAsString()
                                    : o.has("username") && !o.get("username").isJsonNull() ? o.get("username").getAsString() : "";
                            if (!DiscordBot.SNOWFLAKE.matcher(disc).matches() || uuid.isBlank()) continue;
                            Account a = new Account(uuid.toLowerCase(Locale.ROOT), name, disc);
                            d.put(disc, a);
                            u.put(a.uuid(), a);
                        } catch (RuntimeException ignored) {
                        }
                    }
                }
            }
        } catch (IOException ignored) {
        }
        byDiscord = d;
        byUuid = u;
    }

    private static Class<?> apiClass() {
        for (ClassLoader cl : new ClassLoader[]{Thread.currentThread().getContextClassLoader(), SdLinkAccounts.class.getClassLoader()}) {
            if (cl == null) continue;
            try {
                return Class.forName(API, false, cl);
            } catch (ClassNotFoundException | LinkageError ignored) {
            }
        }
        return null;
    }

    private static Account fromApi(String discordId) {
        Class<?> c = apiClass();
        if (c == null) return null;
        try {
            Object acc = c.getMethod("fromDiscordId", String.class).invoke(null, discordId);
            if (acc == null) return null;
            Object uuid = c.getMethod("getUuid").invoke(acc);
            Object name = c.getMethod("getUsername").invoke(acc);
            return uuid == null ? null : new Account(uuid.toString().toLowerCase(Locale.ROOT), name == null ? "" : name.toString(), discordId);
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            return null;   // another SDLink version: the file fallback still works
        }
    }
}
