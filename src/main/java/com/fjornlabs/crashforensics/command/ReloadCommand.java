package com.fjornlabs.crashforensics.command;

import com.fjornlabs.crashforensics.mc.Chat;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;

import java.util.List;

/**
 * /forensics reload: re-reads config.json, discord.json, rules.json and mod-rules.json without a restart.
 */
final class ReloadCommand {
    private ReloadCommand() {
    }

    static LiteralArgumentBuilder<CommandSourceStack> build(ForensicsServices s, List<HelpEntry> help) {
        help.add(new HelpEntry("/forensics reload", "Apply changes to config.json, discord.json, rules.json and mod-rules.json", Perms.staff(s)));
        return Commands.literal("reload").requires(Perms.staff(s)).executes(ctx -> {
            for (String line : s.reloadAll())
                ctx.getSource().sendSuccess(() -> Chat.line(Chat.lookOf(line), line), true);
            return 1;
        });
    }
}
