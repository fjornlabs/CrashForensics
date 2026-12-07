package com.fjornlabs.crashforensics.command;

import com.fjornlabs.crashforensics.core.AuditLog;

import com.fjornlabs.crashforensics.CrashForensics;
import com.fjornlabs.crashforensics.core.IncidentCode;
import com.fjornlabs.crashforensics.core.IncidentView;
import com.fjornlabs.crashforensics.incident.IncidentRating;
import com.fjornlabs.crashforensics.incident.IncidentReport;
import com.fjornlabs.crashforensics.incident.IncidentService;
import com.fjornlabs.crashforensics.incident.Refused;
import com.fjornlabs.crashforensics.mc.Chat;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

import java.util.*;
import java.util.function.Function;

/**
 * /forensics incident <id>                         an incident in chat, with clickable actions
 * /forensics incident <id> status <status>         set its status
 * /forensics incident <id> resolve [what fixed it] resolve it (the text becomes a fix for its findings)
 * /forensics incident <id> tp                      go to where it happened (players only)
 * /forensics recent [player]                       the newest incidents as clickable lines
 * Staff only. Everything that reads incident files runs off the server thread; the answer is sent back on it.
 */
final class IncidentCommand {
    private IncidentCommand() {
    }

    private static final List<String> STATUSES = List.of("new", "investigating", "resolved", "false_positive");

    static LiteralArgumentBuilder<CommandSourceStack> buildIncident(ForensicsServices s, List<HelpEntry> help) {
        var staff = Perms.staff(s);
        help.add(new HelpEntry("/forensics incident <id>", "Show an incident (by its incident ID, e.g. CF-7K3Q9A) with clickable actions", staff));
        help.add(new HelpEntry("/forensics incident <id> resolve [what fixed it]", "Resolve it; the text is saved as a fix for its findings", staff));
        return Commands.literal("incident").requires(staff)
                .then(Commands.argument("id", StringArgumentType.word())
                        .executes(ctx -> show(ctx.getSource(), s, StringArgumentType.getString(ctx, "id")))
                        .then(Commands.literal("status").then(Commands.argument("status", StringArgumentType.word())
                                .suggests((c, b) -> {
                                    STATUSES.forEach(b::suggest);
                                    return b.buildFuture();
                                })
                                .executes(ctx -> setStatus(ctx.getSource(), s, StringArgumentType.getString(ctx, "id"), StringArgumentType.getString(ctx, "status")))))
                        .then(Commands.literal("resolve")
                                .executes(ctx -> resolve(ctx.getSource(), s, StringArgumentType.getString(ctx, "id"), ""))
                                .then(Commands.argument("fix", StringArgumentType.greedyString())
                                        .executes(ctx -> resolve(ctx.getSource(), s, StringArgumentType.getString(ctx, "id"), StringArgumentType.getString(ctx, "fix")))))
                        .then(Commands.literal("tp").executes(ctx -> teleport(ctx.getSource(), s, StringArgumentType.getString(ctx, "id")))));
    }

    static LiteralArgumentBuilder<CommandSourceStack> buildRecent(ForensicsServices s, List<HelpEntry> help) {
        var staff = Perms.staff(s);
        help.add(new HelpEntry("/forensics recent [player]", "The newest incidents (all, or one player's); click one to open it", staff));
        return Commands.literal("recent").requires(staff)
                .executes(ctx -> recent(ctx.getSource(), s, null))
                .then(Commands.argument("player", StringArgumentType.word())
                        .suggests((c, b) -> {
                            Set<String> names = new LinkedHashSet<>();
                            for (IncidentView v : s.incidentViews())
                                if (v.name() != null && !v.name().isEmpty() && names.size() < 50) names.add(v.name());
                            names.forEach(b::suggest);
                            return b.buildFuture();
                        })
                        .executes(ctx -> recent(ctx.getSource(), s, StringArgumentType.getString(ctx, "player"))));
    }

    // ---------------------------------------------------------------- lookups

    /**
     * The incident for a typed id: an incident ID (CF-XXXXXX, any case) or a folder name.
     */
    static IncidentView find(ForensicsServices s, String typed) {
        String code = IncidentCode.parse(typed);
        for (IncidentView v : s.incidentViews()) {
            if (code != null ? IncidentCode.of(v.id()).equals(code) : v.id().equals(typed)) return v;
        }
        return null;
    }

    private static int notFound(CommandSourceStack src, String typed) {
        src.sendFailure(Chat.line(Chat.Tone.ERROR, "No incident " + typed + ". Use the incident ID, like CF-7K3Q9A (see /forensics recent)."));
        return 0;
    }

    /**
     * Off the server thread, then the lines back on it.
     */
    private static void later(CommandSourceStack src, ForensicsServices s, Function<Void, List<Component>> work) {
        MinecraftServer srv = src.getServer();
        s.async(() -> {
            List<Component> lines;
            try {
                lines = work.apply(null);
            } catch (Refused e) {
                lines = List.of(Chat.line(Chat.Tone.ERROR, e.getMessage()));
            } catch (RuntimeException e) {
                CrashForensics.LOGGER.warn("[CrashForensics] command failed: {}", e.toString());
                lines = List.of(Chat.line(Chat.Tone.ERROR, "That did not work; see the server log."));
            }
            List<Component> out = lines;
            srv.execute(() -> out.forEach(l -> src.sendSuccess(() -> l, false)));
        });
    }

    // ---------------------------------------------------------------- show

    private static int show(CommandSourceStack src, ForensicsServices s, String typed) {
        IncidentView v = find(s, typed);
        if (v == null) return notFound(src, typed);
        boolean player = src.getEntity() instanceof ServerPlayer;
        later(src, s, x -> describe(s, v, player));
        return 1;
    }

    static List<Component> describe(ForensicsServices s, IncidentView v, boolean player) {
        IncidentService svc = s.incidents();
        JsonObject d = svc.detail(v.id());
        JsonObject inc = d.getAsJsonObject("incident");
        String code = IncidentCode.of(v.id());
        String status = d.has("status") ? d.get("status").getAsString() : "new";
        String sev = d.get("severityOverride") instanceof JsonObject so ? so.get("severity").getAsString()
                : new IncidentRating(s.suspects(), s.incidentViews(), svc::analysisRank).rate(v).severity();
        List<Component> out = new ArrayList<>();
        out.add(Component.literal("Incident ").withStyle(ChatFormatting.GOLD)
                .append(Component.literal(code).withStyle(st -> st.withColor(ChatFormatting.YELLOW).withBold(true)
                        .withClickEvent(new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, code))
                        .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("Click to copy")))))
                .append(Component.literal("  " + sev.toUpperCase(Locale.ROOT)).withStyle(sevColor(sev))
                        .withStyle(st -> st.withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal(
                                d.get("severityOverride") instanceof JsonObject so2 && so2.has("by") ? "Severity set by " + so2.get("by").getAsString() : "Automatic severity")))))
                .append(Component.literal("  " + statusName(status)).withStyle(ChatFormatting.AQUA)));
        String who = v.name() != null && !v.name().isEmpty() ? v.name() : "Server";
        out.add(Component.literal(" " + who + " · " + IncidentReport.kindTitle(v.category()) + " · " + ago(v.timeMs())
                + (inc.has("reason") ? " · " + clip(inc.get("reason").getAsString(), 80) : "")).withStyle(ChatFormatting.GRAY));
        // what the logs say: probable causes, else the other non-generic findings
        Set<String> generic = new LinkedHashSet<>();
        if (d.get("genericRules") instanceof JsonArray g) for (JsonElement e : g) generic.add(e.getAsString());
        List<String> causes = new ArrayList<>(), other = new ArrayList<>();
        if (d.get("analysis") instanceof JsonArray an) for (JsonElement a : an) {
            if (!(a instanceof JsonObject ao) || !(ao.get("report") instanceof JsonObject rep)) continue;
            for (String part : new String[]{"root", "fallout", "info"})
                if (rep.get(part) instanceof JsonArray list) for (JsonElement f : list) {
                    if (!(f instanceof JsonObject fo) || !fo.has("title") || generic.contains(fo.has("rule") ? fo.get("rule").getAsString() : ""))
                        continue;
                    String t = clip(fo.get("title").getAsString(), 90);
                    if (part.equals("root")) {
                        if (!causes.contains(t) && causes.size() < 3) causes.add(t);
                    } else if (!other.contains(t) && other.size() < 2) other.add(t);
                }
        }
        if (!causes.isEmpty())
            out.add(Component.literal(" Likely cause: ").withStyle(ChatFormatting.GRAY).append(Component.literal(String.join("; ", causes)).withStyle(ChatFormatting.WHITE)));
        else if (!other.isEmpty())
            out.add(Component.literal(" No probable cause; the logs show: ").withStyle(ChatFormatting.GRAY).append(Component.literal(String.join("; ", other)).withStyle(ChatFormatting.WHITE)));
        else
            out.add(Component.literal(" " + (d.get("logs") instanceof JsonArray l && !l.isEmpty() ? "No known cause in the attached logs." : "No logs attached yet.")).withStyle(ChatFormatting.GRAY));
        if (d.get("knownFixes") instanceof JsonArray kf && !kf.isEmpty() && kf.get(0) instanceof JsonObject fx)
            out.add(Component.literal(" Known fix: ").withStyle(ChatFormatting.GRAY).append(Component.literal(clip(fx.get("text").getAsString(), 150)).withStyle(ChatFormatting.GREEN)));
        // actions
        MutableComponent bar = Component.literal(" ");
        String link = s.incidentLink(v.id());
        if (link != null)
            bar.append(button("Open in panel", ChatFormatting.AQUA, new ClickEvent(ClickEvent.Action.OPEN_URL, link), "Opens the panel in your browser"));
        if (!status.equals("investigating"))
            bar.append(button("Investigating", ChatFormatting.YELLOW, run("/forensics incident " + code + " status investigating"), "Set the status to Investigating"));
        if (!status.equals("resolved"))
            bar.append(button("Resolve", ChatFormatting.GREEN, new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, "/forensics incident " + code + " resolve "), "Type what fixed it after the command (optional) and press Enter"));
        if (!status.equals("false_positive"))
            bar.append(button("False positive", ChatFormatting.GRAY, run("/forensics incident " + code + " status false_positive"), "Not a real problem"));
        if (!status.equals("new"))
            bar.append(button("Reopen", ChatFormatting.GRAY, run("/forensics incident " + code + " status new"), "Back to New"));
        if (player && v.lastDim() != null && !v.lastDim().isEmpty())
            bar.append(button("Teleport", ChatFormatting.LIGHT_PURPLE, run("/forensics incident " + code + " tp"), "Go to the chunk where it happened"));
        out.add(bar);
        return out;
    }

    // ---------------------------------------------------------------- changes

    private static int setStatus(CommandSourceStack src, ForensicsServices s, String typed, String status) {
        IncidentView v = find(s, typed);
        if (v == null) return notFound(src, typed);
        String st = status.toLowerCase(Locale.ROOT).replace(' ', '_').replace("falsepositive", "false_positive");
        if (!STATUSES.contains(st)) {
            src.sendFailure(Chat.line(Chat.Tone.ERROR, "Status must be new, investigating, resolved or false_positive."));
            return 0;
        }
        String by = src.getTextName();
        boolean player = src.getEntity() instanceof ServerPlayer;
        later(src, s, x -> {
            s.incidents().setStatus(v.id(), st, by);
            touch(s, v.id());
            CrashForensics.LOGGER.info("[CrashForensics] incident {} set to {} in game by {}", v.id(), st, by);
            AuditLog.note(by, "game", "status", IncidentCode.of(v.id()), st);
            List<Component> out = new ArrayList<>();
            out.add(Chat.line(Chat.Tone.OK, IncidentCode.of(v.id()) + " is now " + statusName(st) + "."));
            out.addAll(describe(s, v, player));
            return out;
        });
        return 1;
    }

    private static int resolve(CommandSourceStack src, ForensicsServices s, String typed, String fix) {
        IncidentView v = find(s, typed);
        if (v == null) return notFound(src, typed);
        String by = src.getTextName();
        String text = fix == null ? "" : fix.strip();
        later(src, s, x -> {
            IncidentService svc = s.incidents();
            String note = "";
            if (!text.isEmpty()) {
                List<String> targets = new ArrayList<>();
                for (IncidentService.FixTarget t : svc.fixTargets(v.id()))
                    if (!t.role().equals("info")) targets.add(t.key());
                svc.addFix(v.id(), text, false, targets, by);
                note = targets.isEmpty() ? " The fix was saved for this incident (no log findings)." : " The fix was saved for its " + targets.size() + " finding(s) and will be suggested for crashes like it.";
            }
            svc.setStatus(v.id(), "resolved", by);
            touch(s, v.id());
            CrashForensics.LOGGER.info("[CrashForensics] incident {} resolved in game by {}{}", v.id(), by, text.isEmpty() ? "" : " (with a fix)");
            AuditLog.note(by, "game", text.isEmpty() ? "status" : "fix", IncidentCode.of(v.id()), text.isEmpty() ? "resolved" : text);
            return List.of(Chat.line(Chat.Tone.OK, IncidentCode.of(v.id()) + " is resolved." + note
                    + (text.isEmpty() ? " Tip: /forensics incident " + IncidentCode.of(v.id()) + " resolve <what fixed it> also saves the fix." : "")
                    + " To tell players the fix, mark it in the panel."));
        });
        return 1;
    }

    private static void touch(ForensicsServices s, String id) {
        var d = s.discord();
        if (d != null) d.touch(id);
    }

    private static int teleport(CommandSourceStack src, ForensicsServices s, String typed) {
        if (!(src.getEntity() instanceof ServerPlayer p)) {
            src.sendFailure(Chat.line(Chat.Tone.ERROR, "Only players can teleport."));
            return 0;
        }
        IncidentView v = find(s, typed);
        if (v == null) return notFound(src, typed);
        String dim = v.lastDim();
        if (dim == null || dim.isEmpty() || !dim.matches("[a-z0-9_.-]+:[a-z0-9_./-]+")) {
            src.sendFailure(Chat.line(Chat.Tone.ERROR, "This incident has no recorded position."));
            return 0;
        }
        int x = v.lastCx() * 16 + 8, z = v.lastCz() * 16 + 8;
        String cmd = s.config().panelTeleportSafe
                ? "execute in " + dim + " run spreadplayers " + x + " " + z + " 0 2 false @s"
                : "execute in " + dim + " run tp @s " + x + " ~ " + z;
        // staff may use this even without vanilla operator rights for /execute: run with full rights, for this player only
        src.getServer().getCommands().performPrefixedCommand(p.createCommandSourceStack().withPermission(4).withSuppressedOutput(), cmd);
        CrashForensics.LOGGER.info("[CrashForensics] {} teleported to incident {} ({} {} {})", p.getGameProfile().getName(), v.id(), dim, x, z);
        src.sendSuccess(() -> Chat.line(Chat.Tone.OK, "Teleported to where " + IncidentCode.of(v.id()) + " happened (" + dim + " " + x + ", " + z + ")."), false);
        return 1;
    }

    // ---------------------------------------------------------------- recent

    private static int recent(CommandSourceStack src, ForensicsServices s, String player) {
        List<IncidentView> list = new ArrayList<>();
        for (IncidentView v : s.incidentViews())
            if (player == null || (v.name() != null && v.name().equalsIgnoreCase(player))) list.add(v);
        list.sort((a, b) -> Long.compare(b.timeMs(), a.timeMs()));
        if (list.isEmpty()) {
            src.sendSuccess(() -> Component.literal(player == null ? "No incidents recorded." : "No incidents for " + player + ".").withStyle(ChatFormatting.GRAY), false);
            return 0;
        }
        List<IncidentView> top = list.subList(0, Math.min(8, list.size()));
        later(src, s, x -> {
            List<Component> out = new ArrayList<>();
            out.add(Component.literal((player == null ? "Newest incidents" : "Newest incidents of " + player) + " (" + list.size() + " in total; click one):").withStyle(ChatFormatting.GOLD));
            for (IncidentView v : top) {
                String code = IncidentCode.of(v.id());
                String st = s.incidents().status(v.id());
                out.add(Component.literal(" " + code).withStyle(st2 -> st2.withColor(ChatFormatting.YELLOW).withBold(true)
                                .withClickEvent(run("/forensics incident " + code))
                                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("Open " + code))))
                        .append(Component.literal("  " + ago(v.timeMs()) + "  " + (v.name() == null || v.name().isEmpty() ? "Server" : v.name()) + "  " + IncidentReport.kindTitle(v.category()) + "  ").withStyle(ChatFormatting.GRAY))
                        .append(Component.literal(statusName(st.isEmpty() ? "new" : st)).withStyle(ChatFormatting.AQUA)));
            }
            return out;
        });
        return 1;
    }

    // ---------------------------------------------------------------- small helpers

    private static ClickEvent run(String command) {
        return new ClickEvent(ClickEvent.Action.RUN_COMMAND, command);
    }

    private static MutableComponent button(String label, ChatFormatting color, ClickEvent click, String hover) {
        return Component.literal("[" + label + "] ").withStyle(st -> st.withColor(color).withClickEvent(click)
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal(hover))));
    }

    private static ChatFormatting sevColor(String s) {
        return switch (s) {
            case "critical" -> ChatFormatting.DARK_RED;
            case "high" -> ChatFormatting.RED;
            case "medium" -> ChatFormatting.YELLOW;
            default -> ChatFormatting.BLUE;
        };
    }

    static String statusName(String s) {
        return switch (s) {
            case "investigating" -> "Investigating";
            case "resolved" -> "Resolved";
            case "false_positive" -> "False positive";
            default -> "New";
        };
    }

    static String ago(long ms) {
        long m = Math.max(0, System.currentTimeMillis() - ms) / 60_000;
        return m < 1 ? "just now" : m < 60 ? m + " min ago" : m < 48 * 60 ? (m / 60) + " h ago" : (m / 1440) + " days ago";
    }

    private static String clip(String s, int max) {
        s = s.replace('\n', ' ').replace("§", "");
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }
}
