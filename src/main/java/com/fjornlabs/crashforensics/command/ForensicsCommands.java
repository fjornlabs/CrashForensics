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
    private ForensicsCommands() {
    }

    public static void register(CommandDispatcher<CommandSourceStack> dispatcher, ForensicsServices services) {
        List<HelpEntry> help = new ArrayList<>();
        var root = Commands.literal("forensics")
                .requires(Perms.helper(services)) // normal players do not see the command at all; helpers only get "panel" and "help"
                .executes(ctx -> HelpCommand.show(ctx.getSource(), help))
                .then(HelpCommand.build(services, help))
                .then(PanelCommand.build(services, help))
                .then(StatusCommand.build(services, help))
                .then(IncidentCommand.buildIncident(services, help))
                .then(IncidentCommand.buildRecent(services, help))
                .then(DiscordCommand.build(services, help))
                .then(MaintenanceCommand.build(services, help))
                .then(ReloadCommand.build(services, help));
        dispatcher.register(root);
        dispatcher.register(LastCrashCommand.build(services));   // for every player
        dispatcher.register(BugReportCommand.build(services));   // for every player
        dispatcher.register(KnownIssuesCommand.build(services));   // for every player
        help.add(new HelpEntry("/bugreport <what happened>", "For every player: report a problem that is not a crash (with the mod's client part: a window to add pictures and their log)", Perms.staff(services)));
        help.add(new HelpEntry("/knownissues", "For every player: known problems and their fixes (fixes marked \"tell players\")", Perms.staff(services)));
        help.add(new HelpEntry("/lastcrash", "For every player: when their last crash was, and a fix staff marked \"tell players\"", Perms.staff(services)));
    }
}
