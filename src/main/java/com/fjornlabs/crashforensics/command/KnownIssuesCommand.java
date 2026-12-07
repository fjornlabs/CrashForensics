package com.fjornlabs.crashforensics.command;

import com.fjornlabs.crashforensics.incident.IncidentService;
import com.fjornlabs.crashforensics.mc.Chat;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * /knownissues for every player: problems staff already know the fix for (fixes marked "tell players" that worked in the
 * last 60 days), so players can help themselves before asking. Reads a small file, so it runs off the server thread.
 */
public final class KnownIssuesCommand {
    private KnownIssuesCommand() {
    }

    public static LiteralArgumentBuilder<CommandSourceStack> build(ForensicsServices s) {
        return Commands.literal("knownissues").executes(ctx -> {
            if (!s.active()) {
                ctx.getSource().sendFailure(Chat.line(Chat.Tone.ERROR, "CrashForensics is not active on this server."));
                return 0;
            }
            CommandSourceStack src = ctx.getSource();
            s.async(() -> {
                List<IncidentService.KnownIssue> list = s.incidents().knownIssues(8);
                src.getServer().execute(() -> {
                    if (list.isEmpty()) {
                        src.sendSuccess(() -> Chat.line(Chat.Tone.INFO, "No known issues right now. If something goes wrong, use /bugreport."), false);
                        return;
                    }
                    src.sendSuccess(() -> Chat.line(Chat.Tone.INFO, "Known issues and what fixes them:"), false);
                    for (IncidentService.KnownIssue k : list) {
                        String what = k.forWhat().isEmpty() ? "" : String.join("; ", k.forWhat()) + ": ";
                        src.sendSuccess(() -> Chat.text(Chat.Tone.PLAIN, " \u2022 " + what).append(Component.literal(k.text()).withStyle(net.minecraft.ChatFormatting.GREEN)), false);
                    }
                });
            });
            return 1;
        });
    }
}
