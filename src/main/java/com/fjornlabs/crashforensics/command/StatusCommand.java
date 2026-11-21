package com.fjornlabs.crashforensics.command;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

import java.util.List;

final class StatusCommand {
    private StatusCommand() {}

    static LiteralArgumentBuilder<CommandSourceStack> build(ForensicsServices s, List<HelpEntry> help) {
        help.add(new HelpEntry("/forensics status", "Counters: events seen, incidents recorded, Discord, panel", Perms.staff(s)));
        return Commands.literal("status").requires(Perms.staff(s)).executes(ctx -> {
            CommandSourceStack src = ctx.getSource();
            if (!s.active()) { src.sendSuccess(() -> Component.literal("CrashForensics is not active."), false); return 0; }
            src.sendSuccess(() -> Component.literal(s.statusLine()), false);
            if (s.discord() != null) src.sendSuccess(() -> Component.literal(s.discord().statusLine()), false);
            src.sendSuccess(() -> Component.literal(s.panelPort() < 0 ? "panel: off" : "panel: on port " + s.panelPort()), false);
            return 1;
        });
    }
}
