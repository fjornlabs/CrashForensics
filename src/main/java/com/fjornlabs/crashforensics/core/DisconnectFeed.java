package com.fjornlabs.crashforensics.core;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * Receives log events (from any thread), decides what is an incident, and queues it.
 * It only reads strings and pushes onto a bounded queue; the server thread later turns each
 * queued item into an incident file. Contains no Minecraft or Log4j types.
 */
public final class DisconnectFeed {
    public record Pending(long wallMs, DisconnectParser.Disconnect disconnect,
                          ReasonFilter.Category category, List<RecentLog.Entry> nearbyErrors) {
    }

    private static final String LOGGER_CONNECTION = "net.minecraft.network.Connection";
    private static final String LOGGER_SERVER = "net.minecraft.server.MinecraftServer";
    private static final int QUEUE_CAP = 256;

    private final ForensicsConfig cfg;
    private volatile ReasonFilter filter;
    private final RecentLog recent = new RecentLog();
    private final ConcurrentLinkedQueue<Pending> queue = new ConcurrentLinkedQueue<>();
    private final AtomicInteger queueSize = new AtomicInteger();
    private final ConcurrentHashMap<String, Long> lastRecordedMs = new ConcurrentHashMap<>();
    private final ArrayDeque<Long> recentRecordTimes = new ArrayDeque<>();

    public final AtomicLong eventsSeen = new AtomicLong();
    public final AtomicLong loginNoise = new AtomicLong();
    public final AtomicLong ignored = new AtomicLong();
    public final AtomicLong queued = new AtomicLong();
    public final AtomicLong droppedCooldown = new AtomicLong();
    public final AtomicLong droppedRate = new AtomicLong();
    public final AtomicLong droppedOverflow = new AtomicLong();

    /**
     * After /forensics reload: rebuild the ignored-reason patterns from the (updated) config.
     */
    public void reloadFilter(Consumer<String> warn) {
        filter = new ReasonFilter(cfg.ignoredReasons, warn);
    }

    public DisconnectFeed(ForensicsConfig cfg, Consumer<String> warn) {
        this.cfg = cfg;
        this.filter = new ReasonFilter(cfg.ignoredReasons, warn);
    }

    public RecentLog recent() {
        return recent;
    }

    /**
     * Ignored disconnects since the start: per pattern how many, and the last 30 (message redacted, which pattern).
     */
    public record Ignored(long atMs, String reason, String pattern) {
    }

    private final Map<String, Long> ignoredHits = new LinkedHashMap<>();
    private final ArrayDeque<Ignored> lastIgnored = new ArrayDeque<>();

    private void noteIgnored(long atMs, String reason, String pattern) {
        synchronized (lastIgnored) {
            if (pattern != null && (ignoredHits.containsKey(pattern) || ignoredHits.size() < 200))
                ignoredHits.merge(pattern, 1L, Long::sum);
            lastIgnored.addLast(new Ignored(atMs, Redactor.clean(reason == null ? "" : reason, 200), pattern));
            while (lastIgnored.size() > 30) lastIgnored.removeFirst();
        }
    }

    public Map<String, Long> ignoredHits() {
        synchronized (lastIgnored) {
            return new LinkedHashMap<>(ignoredHits);
        }
    }

    public List<Ignored> lastIgnored() {
        synchronized (lastIgnored) {
            return new ArrayList<>(lastIgnored);
        }
    }

    /**
     * Cheap pre-check so the appender does not format messages for unrelated loggers.
     */
    public boolean interested(String logger) {
        return DisconnectParser.isDisconnectLogger(logger)
                || LOGGER_CONNECTION.equals(logger)
                || LOGGER_SERVER.equals(logger);
    }

    public void onLogEvent(String logger, String level, String message, String thrownSummary, long millis) {
        eventsSeen.incrementAndGet();
        if (logger == null || message == null) return;

        if (DisconnectParser.isDisconnectLogger(logger)) {
            handleDisconnect(logger, message, millis);
        } else if (LOGGER_CONNECTION.equals(logger)) {
            if ("ERROR".equals(level) || "WARN".equals(level)) {
                String text = message + (thrownSummary != null ? " :: " + thrownSummary : "");
                recent.addError(millis, Redactor.clean(text, 500));
            }
        } else if (LOGGER_SERVER.equals(logger) && message.startsWith("Can't keep up!")) {
            recent.setLag(millis, Redactor.clean(message, 200));
        }
    }

    private void handleDisconnect(String logger, String message, long millis) {
        DisconnectParser.Disconnect d = DisconnectParser.parse(logger, message).orElse(null);
        if (d == null) return;
        if (d.phase() == DisconnectParser.Phase.LOGIN) {
            loginNoise.incrementAndGet(); // scanners and failed logins: counted, never an incident
            return;
        }
        ReasonFilter.Category cat = filter.classify(d.reason());
        List<RecentLog.Entry> nearby = recent.errorsBetween(millis - cfg.networkErrorWindowMs, millis);
        // Real logs: a killed or crashed client is logged as plain "Disconnected", but net.minecraft.network.Connection
        // logs an ERROR (Connection reset by peer) a few milliseconds earlier. A clean quit has no such error.
        if (cat == ReasonFilter.Category.IGNORED && "Disconnected".equalsIgnoreCase(d.reason()) && !nearby.isEmpty()) {
            cat = ReasonFilter.Category.ABRUPT;
        }
        if (cat == ReasonFilter.Category.IGNORED) {
            ignored.incrementAndGet();
            noteIgnored(millis, d.reason(), filter.matchingPattern(d.reason()));
            return;
        }

        String key = (d.name() != null ? d.name() : String.valueOf(d.uuid())).toLowerCase(Locale.ROOT);
        long cooldownMs = cfg.cooldownSecondsPerPlayer * 1000L;
        Long last = lastRecordedMs.get(key);
        if (last != null && millis - last < cooldownMs) {
            droppedCooldown.incrementAndGet();
            return;
        }
        if (!rateAllows(millis)) {
            droppedRate.incrementAndGet();
            return;
        }
        if (queueSize.get() >= QUEUE_CAP) {
            droppedOverflow.incrementAndGet();
            return;
        }
        if (lastRecordedMs.size() > 2000) lastRecordedMs.clear(); // bounded memory; worst case one extra incident
        lastRecordedMs.put(key, millis);

        queue.add(new Pending(millis, d, cat, nearby));
        queueSize.incrementAndGet();
        queued.incrementAndGet();
    }

    private synchronized boolean rateAllows(long millis) {
        while (!recentRecordTimes.isEmpty() && millis - recentRecordTimes.peekFirst() > 60_000) {
            recentRecordTimes.removeFirst();
        }
        if (recentRecordTimes.size() >= cfg.maxIncidentsPerMinute) return false;
        recentRecordTimes.addLast(millis);
        return true;
    }

    /**
     * Server thread: take up to max queued disconnects.
     */
    public void drain(int max, List<Pending> out) {
        for (int i = 0; i < max; i++) {
            Pending p = queue.poll();
            if (p == null) return;
            queueSize.decrementAndGet();
            out.add(p);
        }
    }

    public String statsLine() {
        return "log events seen=" + eventsSeen.get()
                + ", incidents queued=" + queued.get()
                + ", ignored=" + ignored.get()
                + ", login-phase noise=" + loginNoise.get()
                + ", dropped(cooldown/rate/overflow)=" + droppedCooldown.get() + "/" + droppedRate.get() + "/" + droppedOverflow.get();
    }
}
