package com.fjornlabs.crashforensics.command;

import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

/**
 * /lastcrash for every player (not under /forensics, which is staff-only): a short summary of their own newest crash and
 * a known fix, if staff marked one "tell players". The lookup reads files, so it runs off the server thread.
 */
public final class LastCrashCommand {
    private LastCrashCommand() {}

    public static LiteralArgumentBuilder<CommandSourceStack> build(ForensicsServices s) {
        return Commands.literal("lastcrash").executes(ctx -> {
            if (!(ctx.getSource().getEntity() instanceof ServerPlayer p)) {
                ctx.getSource().sendFailure(Component.literal("Only players can use /lastcrash."));
                return 0;
            }
            if (!s.active()) {
                ctx.getSource().sendFailure(Component.literal("Crash Forensics is not active on this server."));
                return 0;
            }
            s.lastCrash(p);
            return 1;
        });
    }
}
