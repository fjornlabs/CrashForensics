package com.fjornlabs.crashforensics.command;

import com.fjornlabs.crashforensics.core.AuditLog;
import com.fjornlabs.crashforensics.mc.Chat;
import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;

import java.util.List;

/**
 * /forensics maintenance [minutes|off]: planned downtime. While it is on, disconnects, lag and health events are not
 * recorded, and a restart is not an unclean stop. Without an argument: whether it is on and until when.
 */
final class MaintenanceCommand {
    private MaintenanceCommand() {
    }

    static LiteralArgumentBuilder<CommandSourceStack> build(ForensicsServices s, List<HelpEntry> help) {
        help.add(new HelpEntry("/forensics maintenance <minutes>|off", "Planned downtime: restarts and disconnects are not recorded as incidents meanwhile", Perms.staff(s)));
        return Commands.literal("maintenance").requires(Perms.staff(s))
                .executes(ctx -> {
                    ctx.getSource().sendSuccess(() -> Chat.line(Chat.Tone.INFO, s.maintenance(-1, "")), false);
                    return 1;
                })
                .then(Commands.literal("off").executes(ctx -> {
                    String by = ctx.getSource().getTextName();
                    String m = s.maintenance(0, by);
                    AuditLog.note(by, "game", "maintenance", "", "ended");
                    ctx.getSource().sendSuccess(() -> Chat.line(Chat.Tone.OK, m), true);
                    return 1;
                }))
                .then(Commands.argument("minutes", IntegerArgumentType.integer(1, 1440)).executes(ctx -> {
                    String by = ctx.getSource().getTextName();
                    int min = IntegerArgumentType.getInteger(ctx, "minutes");
                    String m = s.maintenance(min, by);
                    AuditLog.note(by, "game", "maintenance", "", min + " min");
                    ctx.getSource().sendSuccess(() -> Chat.line(Chat.Tone.WARN, m), true);
                    return 1;
                }));
    }
}
