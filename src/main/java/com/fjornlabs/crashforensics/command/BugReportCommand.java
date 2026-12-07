package com.fjornlabs.crashforensics.command;

import com.fjornlabs.crashforensics.core.IncidentCode;
import com.fjornlabs.crashforensics.incident.Refused;
import com.fjornlabs.crashforensics.mc.Chat;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.server.level.ServerPlayer;

/**
 * /bugreport <what happened>   for every player: report a problem that is not a crash. Players with the mod's client part
 * get the in-game window instead (a client command of the same name), which can also add their own pictures and their log.
 */
public final class BugReportCommand {
    private BugReportCommand() {
    }

    public static LiteralArgumentBuilder<CommandSourceStack> build(ForensicsServices s) {
        return Commands.literal("bugreport")
                .executes(ctx -> {
                    ctx.getSource().sendSuccess(() -> Chat.line(Chat.Tone.INFO, "Describe the problem after the command: /bugreport <what happened>"), false);
                    return 0;
                })
                .then(Commands.argument("text", StringArgumentType.greedyString()).executes(ctx -> {
                    CommandSourceStack src = ctx.getSource();
                    if (!(src.getEntity() instanceof ServerPlayer p)) {
                        src.sendFailure(Chat.line(Chat.Tone.ERROR, "Only players can send bug reports."));
                        return 0;
                    }
                    if (!s.active()) {
                        src.sendFailure(Chat.line(Chat.Tone.ERROR, "Bug reports are not available on this server right now."));
                        return 0;
                    }
                    try {
                        String code = IncidentCode.of(s.bugReport(p, StringArgumentType.getString(ctx, "text")));
                        src.sendSuccess(() -> Chat.line(Chat.Tone.OK, "Thanks, your report was sent to the staff. Its ID is " + code + ". You will get a message here when staff look at it."), false);
                        return 1;
                    } catch (Refused r) {
                        src.sendFailure(Chat.line(Chat.Tone.ERROR, r.getMessage()));
                        return 0;
                    }
                }));
    }
}
