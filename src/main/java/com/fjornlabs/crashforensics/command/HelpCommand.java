package com.fjornlabs.crashforensics.command;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

import java.util.List;

/** /forensics help (and plain /forensics): lists what the sender may use. Normal players never get here: the root is hidden from them. */
final class HelpCommand {
    private HelpCommand() {}

    static LiteralArgumentBuilder<CommandSourceStack> build(ForensicsServices s, List<HelpEntry> help) {
        help.add(new HelpEntry("/forensics help", "Show this list", Perms.staff(s)));
        // staff see everything; admin-only lines are filtered per sender
        return Commands.literal("help").executes(ctx -> show(ctx.getSource(), help));
    }

    static int show(CommandSourceStack src, List<HelpEntry> help) {
        src.sendSuccess(() -> Component.literal("Crash Forensics commands you can use:").withStyle(ChatFormatting.GOLD), false);
        int n = 0;
        for (HelpEntry e : help) {
            if (!e.allowed().test(src)) continue;
            n++;
            src.sendSuccess(() -> Component.literal(e.usage()).withStyle(ChatFormatting.YELLOW)
                    .append(Component.literal("  " + e.text()).withStyle(ChatFormatting.GRAY)), false);
        }
        return n;
    }
}
