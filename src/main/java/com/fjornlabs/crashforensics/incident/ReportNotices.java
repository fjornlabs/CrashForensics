package com.fjornlabs.crashforensics.incident;

import com.fjornlabs.crashforensics.core.IncidentCode;
import com.fjornlabs.crashforensics.core.IncidentView;
import com.fjornlabs.crashforensics.core.SuspectsRunner;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * Which status of each bug report the reporting player was last told about (crash-forensics/report-notices.json), so they
 * hear once when staff start looking at it and once when it is closed: right away when online, else at their next join.
 * A player's own crash or disconnect incident marked false positive is announced the same way (fixes for those reach the
 * player as known-fix messages instead).
 * Reports older than 30 days are not announced any more. Bounded (2000 entries). Thread-safe.
 */
public final class ReportNotices {
    /**
     * One chat line for a player.
     */
    public record Notice(String incidentId, String player, String uuid, String status, String text) {
    }

    private static final long MAX_AGE_MS = 30L * 86_400_000L;
    private static final String SEEDED = "~seeded";
    private final Path file;
    /** False until the incidents that were already false positive before this notice existed are marked as told. */
    private boolean seeded;
    private final Map<String, String> told = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, String> e) {
            return size() > 2000;
        }
    };

    public ReportNotices(Path file) {
        this.file = file;
        try {
            if (Files.isRegularFile(file) && Files.size(file) < 500_000)
                for (var e : JsonParser.parseString(Files.readString(file, StandardCharsets.UTF_8)).getAsJsonObject().entrySet()) {
                    if (e.getKey().equals(SEEDED)) seeded = true;
                    else told.put(e.getKey(), e.getValue().getAsString());
                }
        } catch (IOException | RuntimeException ignored) {
        }
    }

    /**
     * Reports whose status changed since the player was last told. statusOf reads an incident's status. fixOf gives a fix players may see, or null.
     */
    public synchronized List<Notice> due(List<IncidentView> views, Function<String, String> statusOf, Function<String, String> fixOf, long now) {
        List<Notice> out = new ArrayList<>();
        boolean firstRun = !seeded;
        for (IncidentView v : views) {
            boolean report = "report".equals(v.category()), own = playerIncident(v);
            if (!(report || own) || now - v.timeMs() > MAX_AGE_MS || v.name() == null || v.name().isEmpty())
                continue;
            if (own) {
                String st = statusOf.apply(v.id());
                if (!"false_positive".equals(st) || st.equals(told.get(v.id()))) continue;
                if (firstRun) {
                    told.put(v.id(), st);   // marked before this message existed: not news any more
                    continue;
                }
                String what = "client".equals(v.category()) ? "game crash" : "disconnect";
                out.add(new Notice(v.id(), v.name(), v.uuid(), st, "Staff checked your " + what + " " + IncidentCode.of(v.id())
                        + " and found it was not a problem with the server. Nothing to do on your side."));
                continue;
            }
            String st = statusOf.apply(v.id());
            if (st == null || st.isEmpty() || st.equals("new")) continue;
            if (st.equals(told.get(v.id()))) continue;
            String code = IncidentCode.of(v.id());
            String text = switch (st) {
                case "investigating" -> "Staff are looking at your bug report " + code + ".";
                case "resolved" -> {
                    String fix = fixOf.apply(v.id());
                    yield "Your bug report " + code + " was resolved" + (fix == null ? "." : ": " + fix);
                }
                case "false_positive" -> "Your bug report " + code + " was closed by staff: they found nothing to fix.";
                default -> null;
            };
            if (text != null) out.add(new Notice(v.id(), v.name(), v.uuid(), st, text.replace('§', ' ')));
        }
        if (firstRun) {
            seeded = true;
            save();
        }
        return out;
    }

    /** A player's own crash (client) or disconnect incident; not server, lag or health incidents. */
    private static boolean playerIncident(IncidentView v) {
        String c = v.category() == null ? "" : v.category();
        return c.equals("client") || c.isEmpty();
    }

    public synchronized void markTold(String incidentId, String status) {
        told.put(incidentId, status);
        save();
    }

    private void save() {
        JsonObject o = new JsonObject();
        told.forEach(o::addProperty);
        if (seeded) o.addProperty(SEEDED, "1");
        try {
            SuspectsRunner.writeAtomic(file, o + "\n");
        } catch (IOException ignored) {
        }
    }
}
