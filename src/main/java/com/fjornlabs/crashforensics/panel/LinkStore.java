package com.fjornlabs.crashforensics.panel;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * Personal panel links, one per staff member. No Minecraft classes.
 * A link is a long-lasting token tied to one player: it survives restarts, can expire after N days (or never),
 * and can be revoked at any time. Only SHA-256 hashes are kept, in memory and in the file.
 * Making a new link replaces the player's old one.
 */
public final class LinkStore {
    /** expiresMs 0 = never expires. */
    public record Link(UUID id, String name, long createdMs, long expiresMs) {}

    public record LinkInfo(UUID id, String name, long createdMs, long lastUsedMs, long expiresMs) {}

    private record Entry(UUID id, String name, long createdMs, long lastUsedMs, long expiresMs) {}

    private static final int MAX_LINKS = 200;
    private static final long PERSIST_EVERY_MS = 300_000;

    private final LongSupplier clock;
    private final Path file;                  // null = not saved (tests)
    private final Consumer<String> warn;
    private final SecureRandom random = new SecureRandom();
    private final Map<String, Entry> byHash = new HashMap<>();
    private long lastPersist;
    private boolean dirty;

    public LinkStore(LongSupplier clock, Path file, Consumer<String> warn) {
        this.clock = clock; this.file = file; this.warn = warn;
        this.lastPersist = clock.getAsLong();
        load();
    }

    /** New link token for this player (replaces their old one). days = 0 means never expires. Shown once, never stored in clear. */
    public synchronized String create(UUID id, String name, int days) {
        long now = clock.getAsLong();
        purge(now);
        byHash.values().removeIf(e -> e.id().equals(id));
        while (byHash.size() >= MAX_LINKS) dropOldest();
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        byHash.put(hash(token), new Entry(id, name, now, now, days <= 0 ? 0 : now + days * 86_400_000L));
        persist(now);
        return token;
    }

    /** @return the link, or null if unknown or expired. A valid lookup counts as use. */
    public synchronized Link lookup(String token) {
        if (token == null || token.length() < 20 || token.length() > 100) return null;
        long now = clock.getAsLong();
        purge(now);
        String h = hash(token);
        Entry e = byHash.get(h);
        if (e == null) return null;
        byHash.put(h, new Entry(e.id(), e.name(), e.createdMs(), now, e.expiresMs()));
        dirty = true;
        if (now - lastPersist > PERSIST_EVERY_MS) persist(now);
        return new Link(e.id(), e.name(), e.createdMs(), e.expiresMs());
    }

    public synchronized boolean revoke(UUID id) {
        boolean any = byHash.values().removeIf(e -> e.id().equals(id));
        if (any) persist(clock.getAsLong());
        return any;
    }

    /** By player name, case-insensitive. @return how many links were removed */
    public synchronized int revokeByName(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        int before = byHash.size();
        byHash.values().removeIf(e -> e.name().toLowerCase(Locale.ROOT).equals(n));
        int removed = before - byHash.size();
        if (removed > 0) persist(clock.getAsLong());
        return removed;
    }

    public synchronized List<LinkInfo> links() {
        purge(clock.getAsLong());
        List<LinkInfo> out = new ArrayList<>();
        for (Entry e : byHash.values()) out.add(new LinkInfo(e.id(), e.name(), e.createdMs(), e.lastUsedMs(), e.expiresMs()));
        out.sort(Comparator.comparing(LinkInfo::name, String.CASE_INSENSITIVE_ORDER));
        return out;
    }

    /** Saves last-used times. Call on shutdown. */
    public synchronized void shutdown() {
        if (dirty) persist(clock.getAsLong());
    }

    public synchronized int size() { purge(clock.getAsLong()); return byHash.size(); }

    // ------------------------------------------------------------------ internals

    private void dropOldest() {
        String oldest = null; long t = Long.MAX_VALUE;
        for (Map.Entry<String, Entry> e : byHash.entrySet()) if (e.getValue().lastUsedMs() < t) { t = e.getValue().lastUsedMs(); oldest = e.getKey(); }
        if (oldest != null) byHash.remove(oldest);
    }

    private void purge(long now) {
        boolean removed = false;
        for (Iterator<Entry> it = byHash.values().iterator(); it.hasNext(); ) {
            Entry e = it.next();
            if (e.expiresMs() > 0 && now > e.expiresMs()) { it.remove(); removed = true; }
        }
        if (removed) persist(now);
    }

    private static String hash(String token) {
        try {
            return Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(token.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private void persist(long now) {
        lastPersist = now;
        dirty = false;
        if (file == null) return;
        JsonArray arr = new JsonArray();
        for (Map.Entry<String, Entry> me : byHash.entrySet()) {
            Entry e = me.getValue();
            JsonObject o = new JsonObject();
            o.addProperty("hash", me.getKey());
            o.addProperty("uuid", e.id().toString());
            o.addProperty("name", e.name());
            o.addProperty("createdMs", e.createdMs());
            o.addProperty("lastUsedMs", e.lastUsedMs());
            o.addProperty("expiresMs", e.expiresMs());
            arr.add(o);
        }
        JsonObject root = new JsonObject();
        root.addProperty("schema", 1);
        root.addProperty("note", "Hashes only. Delete this file to revoke every personal panel link.");
        root.add("links", arr);
        try {
            Files.createDirectories(file.toAbsolutePath().getParent());
            Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
            Files.writeString(tmp, new GsonBuilder().setPrettyPrinting().create().toJson(root) + "\n", StandardCharsets.UTF_8);
            try { Files.setPosixFilePermissions(tmp, PosixFilePermissions.fromString("rw-------")); } catch (UnsupportedOperationException | IOException ignored) { }
            try { Files.move(tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING); }
            catch (java.nio.file.AtomicMoveNotSupportedException ex) { Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING); }
        } catch (IOException ex) {
            warn.accept("could not save panel links: " + ex.getMessage());
        }
    }

    private void load() {
        if (file == null || !Files.isRegularFile(file)) return;
        try {
            JsonObject root = JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject();
            for (JsonElement el : root.getAsJsonArray("links")) {
                try {
                    JsonObject o = el.getAsJsonObject();
                    String h = o.get("hash").getAsString();
                    if (h.length() > 100 || byHash.size() >= MAX_LINKS) continue;
                    byHash.put(h, new Entry(UUID.fromString(o.get("uuid").getAsString()), o.get("name").getAsString(),
                            o.get("createdMs").getAsLong(), o.get("lastUsedMs").getAsLong(), o.get("expiresMs").getAsLong()));
                } catch (RuntimeException skip) { /* one bad row does not lose the others */ }
            }
        } catch (IOException | RuntimeException e) {
            warn.accept("panel links file unreadable (" + e.getMessage() + "); starting without them");
        }
    }
}
