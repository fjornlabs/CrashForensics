package com.fjornlabs.crashforensics.analyzer;

import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Watchdog crashes: the crash report holds the stack of the server thread at the moment the watchdog gave up. This reads
 * that stack and names what the thread was busy with (mob pathfinding, world generation, chunk saving, a command, ...)
 * and the first mod whose code is on it. One stack is one moment, so this is a strong hint, not proof. No I/O; bounded.
 */
final class FreezeDiagnosis {
    static final String RULE_ID = "server.freeze-cause";
    private static final int MAX_FRAMES = 400;
    private static final Pattern WATCHDOG = Pattern.compile("(?i)single server tick took [0-9.]+ seconds");
    // "at TRANSFORMER/create@6.0.4/com.simibubi.create.Foo.bar(Foo.java:12)" or "at java.base@21/java.util.X.y(...)"
    private static final Pattern FRAME = Pattern.compile("^\\s+at (?:([A-Za-z-]+)/)?(?:([a-z0-9_.-]+)(?:@[^/\\s]+)?/)?([\\w$.]+)\\.([\\w$<>]+)\\(");
    // mods run in the TRANSFORMER (game) layer; so do these two, which are not mods for this purpose
    private static final Set<String> NOT_A_MOD = Set.of("minecraft", "neoforge");

    /**
     * What the thread was doing, checked from the innermost frame outwards: the first frame that matches decides.
     */
    private record Activity(String label, Pattern where, String explanation, String action) {
    }

    private static final List<Activity> ACTIVITIES = List.of(
            new Activity("waiting for another thread (possible deadlock)", Pattern.compile("^(java\\.lang\\.Object\\.wait|java\\.lang\\.Thread\\.sleep|jdk\\.internal\\.misc\\.Unsafe\\.park|java\\.util\\.concurrent\\.locks\\.LockSupport\\.park|java\\.util\\.concurrent\\.CompletableFuture\\.(join|get))"),
                    "The server thread was not working but waiting for something else: another thread, a lock, a network reply or a file. If the waiting never ends, the server freezes even with no load. Usually a mod bug (a deadlock) or a blocking call on the main thread.",
                    "Look at the other threads in the crash report's thread dump that hold a lock (\"Locked ownable synchronizers\", \"BLOCKED on\"). The mod named on those stacks is the first suspect."),
            new Activity("mob pathfinding", Pattern.compile("^net\\.minecraft\\.world\\.(level\\.pathfinder|entity\\.ai\\.navigation)\\."),
                    "Mobs were looking for a path. Each path search reads many blocks; many mobs in a small space, mobs that cannot reach their goal, or huge open areas make it very expensive.",
                    "Check for crowded mob farms or animal pens near the players online at the time (Lag incidents and /forensics show the entities around them). Thin them out or limit them with a mob cap mod."),
            new Activity("mob AI", Pattern.compile("^net\\.minecraft\\.world\\.entity\\.(ai\\.(goal|behavior|sensing|memory)|ai\\.Brain)"),
                    "Mobs were running their AI (goals, sensors, villager brains). Very many mobs, or villagers with large workstation and bed searches, make this slow.",
                    "Look for large numbers of villagers or other mobs in one place and reduce them."),
            new Activity("world generation", Pattern.compile("^net\\.minecraft\\.world\\.level\\.(levelgen\\.|chunk\\.status\\.|chunk\\.ChunkGenerator)"),
                    "The server was generating new terrain (or waiting for it). New chunks are expensive, especially with world-generation mods, and a broken structure or feature can loop for a very long time.",
                    "Pre-generate the world (for example with Chunky) and set a world border. If it keeps happening at one spot, a structure or feature mod there is the suspect."),
            new Activity("natural mob spawning", Pattern.compile("^net\\.minecraft\\.world\\.level\\.NaturalSpawner\\."),
                    "The server was spawning mobs naturally. Normally cheap; very slow when the mob caps are raised a lot or chunks around the players are slow to load.",
                    "Check mob cap settings (and mods that change them) and whether chunks around the players were still loading."),
            new Activity("saving or loading chunks (disk)", Pattern.compile("^net\\.minecraft\\.world\\.level\\.chunk\\.storage\\.|^net\\.minecraft\\.nbt\\.NbtIo|^java\\.(io\\.|nio\\.channels\\.FileChannel)|^sun\\.nio\\.ch\\.FileDispatcher"),
                    "The server thread was reading or writing world files. A slow or full disk, a network drive, a backup running at the same time, or a corrupted region file can block it.",
                    "Check the free disk space and disk speed; do not run backups that lock the world folder. If it always happens in one area, that region file may be damaged."),
            new Activity("light updates", Pattern.compile("^net\\.minecraft\\.world\\.level\\.lighting\\."),
                    "The server was recalculating light. Very large block changes (a big /fill, an explosion, a world edit) cause huge light updates.",
                    "Avoid huge edits while players are online, or use a mod that defers light updates."),
            new Activity("redstone", Pattern.compile("^net\\.minecraft\\.world\\.level\\.(redstone\\.|block\\.(RedStoneWireBlock|DiodeBlock|PistonBaseBlock|ObserverBlock))"),
                    "The server was updating redstone. A fast clock, a large contraption or a redstone loop can take more than a whole tick.",
                    "Find the contraption near the players online at the time and slow it down or remove it."),
            new Activity("an explosion", Pattern.compile("^net\\.minecraft\\.world\\.level\\.Explosion"),
                    "The server was calculating an explosion. Many TNT or mod explosions at once are very expensive.",
                    "Look for TNT chains, withers or mod explosives used at the time."),
            new Activity("fluid updates", Pattern.compile("^net\\.minecraft\\.world\\.level\\.(material\\.|block\\.LiquidBlock)"),
                    "The server was updating flowing water or lava. Huge fluid flows (an emptied ocean, lava casts) cause long updates.",
                    "Look for large fluid changes near the players online at the time."),
            new Activity("a command", Pattern.compile("^net\\.minecraft\\.commands\\.(Commands\\.performCommand|execution\\.)|^net\\.minecraft\\.server\\.commands\\."),
                    "A command was running: a very large /fill, /clone, /execute over many entities, or a function or command block doing too much in one tick.",
                    "Check what commands, functions or command blocks ran just before the crash (the server log)."),
            new Activity("block entity ticking", Pattern.compile("^net\\.minecraft\\.world\\.level\\.(Level\\.tickBlockEntities|chunk\\.LevelChunk\\$(BoundTickingBlockEntity|RebindableTickingBlockEntityWrapper))"),
                    "Block entities (machines, hoppers, chests, mod blocks) were ticking. One block entity doing too much, or thousands of them, can stall the server.",
                    "Lag incidents list the block entities around the players. The mod named here, if any, owns the block entity that was running."),
            new Activity("entity movement and collisions", Pattern.compile("^net\\.minecraft\\.world\\.entity\\.(Entity\\.(move|collide)|LivingEntity\\.(pushEntities|travel))|^net\\.minecraft\\.world\\.level\\.(entity\\.|Level\\.getEntities)"),
                    "Entities were moving and pushing each other. Many entities packed into one block (mob farms, item piles, minecart stacks) make collisions extremely slow.",
                    "Look for crowded entities near the players online at the time; keep the maxEntityCramming game rule at its default (24)."),
            new Activity("entity ticking", Pattern.compile("^net\\.minecraft\\.server\\.level\\.ServerLevel\\.tickNonPassenger|^net\\.minecraft\\.world\\.entity\\."),
                    "Entities were being ticked. Too many entities, or one entity in a bad state, can take a whole tick.",
                    "Check the entity counts in recent Lag incidents."),
            new Activity("network packets", Pattern.compile("^net\\.minecraft\\.network\\.|^io\\.netty\\.|^net\\.minecraft\\.server\\.network\\."),
                    "The server thread was handling network packets from players. A flood of packets or a mod packet doing heavy work on the main thread can stall it.",
                    "Check which players were online and what they were doing; a mod's network handler on the stack is the suspect.")
    );

    private static final Activity IDLE = new Activity("nothing: the server was idle, the whole process was paused", Pattern.compile("$^"),
            "The server thread was idle, waiting for the next tick, so the game itself was not busy. The whole Java process was held up from outside: the host paused or overloaded the machine (VM steal time, a suspended container), the system was swapping, or a very long garbage collection stopped every thread.",
            "Check the host: CPU and memory of the machine, swap use, and whether the server was paused or migrated. Give the JVM less memory than the machine has free, and look for long GC pauses in the log.");

    private FreezeDiagnosis() {
    }

    /**
     * @return a finding for a watchdog crash report, or null if this is not one or no stack was found.
     */
    static Finding diagnose(String[] lines, boolean crashReport) {
        if (!crashReport) return null;
        int watch = -1;
        for (int i = 0; i < Math.min(lines.length, 60); i++)
            if (WATCHDOG.matcher(lines[i]).find()) {
                watch = i;
                break;
            }
        if (watch < 0) return null;
        // the stack right under the watchdog error is the server thread's; else the "Server thread" entry of the thread dump
        List<String[]> frames = frames(lines, watch + 1);
        int at = watch + 2;
        if (frames.isEmpty()) {
            for (int i = 0; i < lines.length; i++)
                if (lines[i].startsWith("\"Server thread\"")) {
                    frames = frames(lines, i + 1);
                    at = i + 2;
                    break;
                }
        }
        if (frames.isEmpty()) return null;

        Activity act = null;
        boolean waitingForNextTick = false, inTick = false;
        for (String[] f : frames) {
            String call = f[1] + "." + f[2];
            if (call.equals("net.minecraft.server.MinecraftServer.waitUntilNextTick")) waitingForNextTick = true;
            if (call.equals("net.minecraft.server.MinecraftServer.tickServer") || call.equals("net.minecraft.server.MinecraftServer.tickChildren"))
                inTick = true;
        }
        if (waitingForNextTick && !inTick) act = IDLE;
        String actFrame = act == IDLE ? "MinecraftServer.waitUntilNextTick" : null;
        String mod = null, modFrame = null;
        for (String[] f : frames) {
            String call = f[1] + "." + f[2];
            if (act == null) for (Activity a : ACTIVITIES)
                if (a.where.matcher(call).find()) {
                    act = a;
                    actFrame = call;
                    break;
                }
            if (mod == null && f[0] != null && !NOT_A_MOD.contains(f[0])) {
                mod = f[0];
                modFrame = call;
            }
            if (act != null && mod != null) break;
        }
        Map<String, String> vals = new LinkedHashMap<>();
        vals.put("busyWith", act != null ? act.label : "unknown");
        if (mod != null) vals.put("mod", mod);
        vals.put("innermost", shorten(frames.get(0)[1] + "." + frames.get(0)[2]));
        if (actFrame != null) vals.put("where", shorten(actFrame));
        if (modFrame != null) vals.put("modCode", shorten(modFrame));

        String title = act == null && mod == null ? "Where it froze: no known pattern on the server thread's stack"
                : "Where it froze: " + (act != null ? act.label : "mod code") + (mod != null ? " (in " + mod + ")" : "");
        StringBuilder expl = new StringBuilder();
        expl.append(act != null ? act.explanation : "The stack of the frozen server thread does not match a known pattern.");
        if (mod != null)
            expl.append(" Code from the mod \"").append(mod).append("\" was on the stack (").append(shorten(modFrame)).append("), so it was involved; it is the first suspect, but it may only have been called by something else.");
        else if (act != null && act != IDLE)
            expl.append(" Only Minecraft and NeoForge code was on the stack, so this is most likely caused by what is in the world, not by a mod.");
        expl.append(" This is one moment of the freeze: if it happens again with a different stack, the cause is general load rather than this one thing.");
        String action = act != null ? act.action : "Open the crash report and read the stack under the watchdog error from the top; the first mod named there is the best lead.";
        Rule r = new Rule(RULE_ID, "critical", Rule.Role.ROOT, Rule.Scope.TEXT, false, true, WATCHDOG, 0, Map.of(), List.of(),
                title, expl.toString(), action, "", false);
        return new Finding(r, 1, Math.min(at, lines.length), vals, title, expl.toString(), action);
    }

    /**
     * Frames from line `from` until the stack ends. [0] = mod id (game layer only) or null, [1] = class, [2] = method.
     */
    private static List<String[]> frames(String[] lines, int from) {
        List<String[]> out = new ArrayList<>();
        for (int i = from; i < lines.length && out.size() < MAX_FRAMES; i++) {
            String ln = lines[i];
            if (ln.isBlank()) break;
            Matcher m = FRAME.matcher(ln.length() > 600 ? ln.substring(0, 600) : ln);
            if (m.find())
                out.add(new String[]{"TRANSFORMER".equals(m.group(1)) ? m.group(2) : null, m.group(3), m.group(4)});
            else if (!ln.startsWith("\t") && !ln.startsWith(" ")) break;
        }
        return out;
    }

    /**
     * "net.minecraft.world.level.pathfinder.PathFinder.findPath" -> "PathFinder.findPath" (with the mod package kept short).
     */
    private static String shorten(String call) {
        String[] p = call.split("\\.");
        if (p.length < 2) return call;
        return p[p.length - 2] + "." + p[p.length - 1];
    }
}
