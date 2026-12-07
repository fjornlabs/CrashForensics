package com.fjornlabs.crashforensics.mc;

import net.minecraft.commands.CommandSource;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.Style;
import net.minecraft.server.MinecraftServer;
import net.neoforged.fml.ModList;

import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Runs the spark profiler mod when it is installed (never required): its own commands, as the server console, through
 * the normal command system, and catches the viewer link spark answers with (spark uploads the result to its own viewer,
 * spark.lucko.me; that is spark's behaviour). One run at a time. Server thread for starting; the link arrives later.
 */
public final class SparkBridge {
    private static final Pattern URL = Pattern.compile("https://[^\\s\"'<>]+");
    private final AtomicBoolean busy = new AtomicBoolean();
    private final AtomicLong busySince = new AtomicLong();

    public static boolean installed() {
        try {
            return ModList.get().isLoaded("spark");
        } catch (RuntimeException | LinkageError e) {
            return false;
        }
    }

    /**
     * A run is going (a stuck run counts as finished after 10 minutes).
     */
    public boolean busy() {
        if (busy.get() && System.currentTimeMillis() - busySince.get() > 10 * 60_000L) busy.set(false);
        return busy.get();
    }

    /**
     * The profiler for the given seconds (only ticks over 50 ms when onlySlowTicks). False when not started (not installed or busy).
     */
    public boolean profile(MinecraftServer server, int seconds, boolean onlySlowTicks, Consumer<String> onLink, Consumer<String> log) {
        int s = Math.max(10, Math.min(300, seconds));
        return run(server, "spark profiler start --timeout " + s + (onlySlowTicks ? " --only-ticks-over 50" : ""), s + 90, onLink, log);
    }

    /**
     * A summary of what fills the memory (heap summary).
     */
    public boolean heapSummary(MinecraftServer server, Consumer<String> onLink, Consumer<String> log) {
        return run(server, "spark heapsummary", 120, onLink, log);
    }

    private boolean run(MinecraftServer server, String command, int waitSeconds, Consumer<String> onLink, Consumer<String> log) {
        if (!installed() || server == null) return false;
        busy();   // clears a stuck run
        if (!busy.compareAndSet(false, true)) return false;
        busySince.set(System.currentTimeMillis());
        AtomicBoolean done = new AtomicBoolean();
        CommandSource capture = new CommandSource() {
            @Override
            public void sendSystemMessage(Component c) {
                String link = linkIn(c);
                if (link != null && done.compareAndSet(false, true)) {
                    busy.set(false);
                    try {
                        onLink.accept(link);
                    } catch (RuntimeException e) {
                        log.accept("spark result could not be stored: " + e.getClass().getSimpleName());
                    }
                }
            }

            @Override
            public boolean acceptsSuccess() {
                return true;
            }

            @Override
            public boolean acceptsFailure() {
                return true;
            }

            @Override
            public boolean shouldInformAdmins() {
                return false;
            }
        };
        try {
            CommandSourceStack src = server.createCommandSourceStack().withSource(capture).withPermission(4);
            server.getCommands().performPrefixedCommand(src, command);
            log.accept("spark: started '" + command + "'");
        } catch (RuntimeException e) {
            busy.set(false);
            log.accept("spark command failed: " + e.getClass().getSimpleName());
            return false;
        }
        Thread t = new Thread(() -> {   // give up after a while if spark never answers with a link
            try {
                Thread.sleep(waitSeconds * 1000L);
            } catch (InterruptedException ignored) {
            }
            if (done.compareAndSet(false, true)) {
                busy.set(false);
                log.accept("spark: no result link arrived for '" + command + "'");
            }
        }, "CrashForensics-SparkWait");
        t.setDaemon(true);
        t.start();
        return true;
    }

    /**
     * The first viewer link in a message: a click link, or a URL in the text.
     */
    static String linkIn(Component c) {
        String[] found = {null};
        c.visit((Style style, String text) -> {
            ClickEvent ce = style.getClickEvent();
            if (ce != null && ce.getAction() == ClickEvent.Action.OPEN_URL && ok(ce.getValue())) {
                found[0] = ce.getValue();
                return Optional.of(Boolean.TRUE);
            }
            Matcher m = URL.matcher(text);
            if (m.find() && ok(m.group())) {
                found[0] = m.group();
                return Optional.of(Boolean.TRUE);
            }
            return Optional.empty();
        }, Style.EMPTY);
        return found[0];
    }

    private static boolean ok(String url) {
        return url != null && url.length() < 300 && url.startsWith("https://") && !url.contains("github.com") && !url.contains("discord");
    }
}
