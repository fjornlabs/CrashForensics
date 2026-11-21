package com.fjornlabs.crashforensics.command;

import com.mojang.brigadier.CommandDispatcher;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;

import java.util.ArrayList;
import java.util.List;

/**
 * Registers /forensics and all its subcommands. One class per command in this folder; each adds its own
 * lines to the help list, so /forensics help can never drift from what exists.
 * The whole command needs staff (see Perms), so normal players cannot see or complete it. Only the
 * admin lines (other people's panel access) need more.
 */
public final class ForensicsCommands {
    private ForensicsCommands() {}

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, ForensicsServices services) {
        List<HelpEntry> help = new ArrayList<>();
        var root = Commands.literal("forensics")
                .requires(Perms.staff(services)) // normal players do not see the command at all
                .executes(ctx -> HelpCommand.show(ctx.getSource(), help))
                .then(HelpCommand.build(services, help))
                .then(PanelCommand.build(services, help))
                .then(StatusCommand.build(services, help))
                .then(SuspectsCommand.build(services, help))
                .then(DiscordCommand.build(services, help))
                .then(ReloadCommand.build(services, help));
        dispatcher.register(root);
        dispatcher.register(LastCrashCommand.build(services));   // for every player
    }
}
