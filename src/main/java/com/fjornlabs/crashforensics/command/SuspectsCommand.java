package com.fjornlabs.crashforensics.command;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

import java.util.List;

final class SuspectsCommand {
    private SuspectsCommand() {}

    static LiteralArgumentBuilder<CommandSourceStack> build(ForensicsServices s, List<HelpEntry> help) {
        help.add(new HelpEntry("/forensics suspects", "Ranked suspect chunks and block entity types", Perms.staff(s)));
        return Commands.literal("suspects").requires(Perms.staff(s)).executes(ctx -> {
            String text = s.suspectsText(); // immutable String published by the writer thread
            for (String line : text.split("\n")) {
                if (!line.isBlank()) ctx.getSource().sendSuccess(() -> Component.literal(line), false);
            }
            return 1;
        });
    }
}
