package com.fjornlabs.crashforensics.command;

import com.fjornlabs.crashforensics.core.IncidentView;
import com.fjornlabs.crashforensics.mc.Chat;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;

import java.util.List;

final class StatusCommand {
    private StatusCommand() {
    }

    /**
     * A plain summary: how the server runs, what needs attention, and whether Discord and the panel work.
     */
    static LiteralArgumentBuilder<CommandSourceStack> build(ForensicsServices s, List<HelpEntry> help) {
        help.add(new HelpEntry("/forensics status", "How the server is doing, what needs attention, and whether Discord and the panel work", Perms.staff(s)));
        return Commands.literal("status").requires(Perms.staff(s)).executes(ctx -> {
            CommandSourceStack src = ctx.getSource();
            if (!s.active()) {
                src.sendFailure(Chat.line(Chat.Tone.ERROR, "CrashForensics is not active."));
                return 0;
            }
            JsonObject live = s.liveStatus();
            MinecraftServer srv = src.getServer();
            s.async(() -> {
                int open = 0, day = 0;
                long now = System.currentTimeMillis();
                for (IncidentView v : s.incidentViews()) {
                    String st = s.incidents().status(v.id());
                    if (!st.equals("resolved") && !st.equals("false_positive")) open++;
                    if (now - v.timeMs() <= 86_400_000L) day++;
                }
                int alerts = 0;
                if (s.suspects() instanceof JsonObject su)
                    for (String k : new String[]{"chunkPeaks", "repeatSpots", "modSuspects", "systemAlerts"})
                        if (su.get(k) instanceof JsonArray a) alerts += a.size();
                int openF = open, dayF = day, alertsF = alerts;
                srv.execute(() -> {
                    src.sendSuccess(() -> Component.literal("CrashForensics").withStyle(ChatFormatting.GOLD), false);
                    if (live != null) {
                        double tps = live.has("tpsValue") ? live.get("tpsValue").getAsDouble() : 20;
                        String mem = live.has("memMaxMb") ? "  ·  memory " + live.get("memUsedMb").getAsInt() + " / " + live.get("memMaxMb").getAsInt() + " MB" : "";
                        src.sendSuccess(() -> Component.literal(" TPS " + live.get("tps").getAsString()).withStyle(tps < 15 ? ChatFormatting.RED : tps < 19 ? ChatFormatting.YELLOW : ChatFormatting.GREEN)
                                .append(Component.literal("  ·  " + live.get("players").getAsInt() + " online" + mem + "  ·  up " + live.get("upFor").getAsString()).withStyle(ChatFormatting.GRAY)), false);
                        src.sendSuccess(() -> Component.literal(" Last server crash: " + live.get("lastServerCrash").getAsString()).withStyle(ChatFormatting.GRAY), false);
                    }
                    src.sendSuccess(() -> Component.literal(" " + openF + " open incident" + (openF == 1 ? "" : "s") + ", " + dayF + " in the last 24 h, " + alertsF + " alert" + (alertsF == 1 ? "" : "s"))
                            .withStyle(openF > 0 ? ChatFormatting.YELLOW : ChatFormatting.GREEN)
                            .append(Component.literal("  [recent]").withStyle(st -> st.withColor(ChatFormatting.AQUA)
                                    .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/forensics recent")))), false);
                    var d = s.discord();
                    src.sendSuccess(() -> Component.literal(" " + (d == null ? "Discord: off" : d.statusLine())).withStyle(ChatFormatting.GRAY), false);
                    src.sendSuccess(() -> Component.literal(" " + (s.panelPort() < 0 ? "Panel: off" : "Panel: on port " + s.panelPort() + (s.panelTls() ? " (HTTPS)" : "")) + "  ·  " + s.statusLine()).withStyle(ChatFormatting.DARK_GRAY), false);
                });
            });
            return 1;
        });
    }
}
