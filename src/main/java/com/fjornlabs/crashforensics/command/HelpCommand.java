package com.fjornlabs.crashforensics.command;

import com.fjornlabs.crashforensics.mc.Chat;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;

import java.util.List;

/**
 * /forensics help (and plain /forensics): lists what the sender may use. Normal players never get here: the root is hidden from them.
 */
final class HelpCommand {
    private HelpCommand() {
    }

    static LiteralArgumentBuilder<CommandSourceStack> build(ForensicsServices s, List<HelpEntry> help) {
        help.add(new HelpEntry("/forensics help", "Show this list", Perms.staff(s)));
        // staff see everything; admin-only lines are filtered per sender
        return Commands.literal("help").executes(ctx -> show(ctx.getSource(), help));
    }

    static int show(CommandSourceStack src, List<HelpEntry> help) {
        src.sendSuccess(() -> Chat.line(Chat.Tone.PLAIN, "Commands you can use (click one to type it):"), false);
        int n = 0;
        for (HelpEntry e : help) {
            if (!e.allowed().test(src)) continue;
            n++;
            String typed = e.usage().replaceAll("[\\[<].*$", "").strip() + " ";
            src.sendSuccess(() -> Component.literal(" " + e.usage()).withStyle(st -> st.withColor(ChatFormatting.YELLOW)
                            .withClickEvent(new ClickEvent(ClickEvent.Action.SUGGEST_COMMAND, typed))
                            .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("Click to type " + typed.strip()))))
                    .append(Component.literal("  " + e.text()).withStyle(ChatFormatting.GRAY)), false);
        }
        return n;
    }
}
