package com.fjornlabs.crashforensics.command;

import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.level.ServerPlayer;

import java.util.function.Predicate;

/**
 * Who may run what. Normal players pass nothing, so they do not even see /forensics.
 * - helper: /forensics panel only (LuckPerms crashforensics.helper, or operator fallback; staff and admins count too)
 * - staff: every /forensics command (LuckPerms crashforensics.staff, or operator fallback; admins count too)
 * - admin: staff plus revoking/listing other people's panel access (crashforensics.admin, or higher operator)
 * Console and command blocks (no player) are judged by their permission level.
 */
final class Perms {
    private Perms() {
    }

    static Predicate<CommandSourceStack> helper(ForensicsServices s) {
        return src -> src.getEntity() instanceof ServerPlayer sp
                ? s.isHelper(sp)
                : src.hasPermission(s.config().panelHelperFallbackLevel);
    }

    static Predicate<CommandSourceStack> staff(ForensicsServices s) {
        return src -> src.getEntity() instanceof ServerPlayer sp
                ? s.isStaff(sp)
                : src.hasPermission(s.config().panelStaffFallbackLevel);
    }

    static Predicate<CommandSourceStack> admin(ForensicsServices s) {
        return src -> src.getEntity() instanceof ServerPlayer sp
                ? s.isAdmin(sp)
                : src.hasPermission(s.config().panelAdminFallbackLevel);
    }
}
