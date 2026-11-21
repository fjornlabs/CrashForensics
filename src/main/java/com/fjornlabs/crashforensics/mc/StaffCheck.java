package com.fjornlabs.crashforensics.mc;

import net.minecraft.server.level.ServerPlayer;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Decides who counts as staff (all /forensics commands, panel) and who as admin (also other people's panel access).
 * 1) If the LuckPerms API is present, its answer for the permission node wins when it is explicit (true or false).
 *    The API is reached by reflection, so this mod has no dependency on LuckPerms and still loads without it.
 * 2) Otherwise (no LuckPerms, or the node is not set for that player) vanilla operator level decides.
 * NeoForge 1.21.1 has no built-in permission-node API as far as I know; verify if you rely on another permissions mod.
 */
final class StaffCheck {
    private final String staffNode, adminNode;
    private final int staffLevel, adminLevel;
    private final Consumer<String> log;
    private Method getUserManager, getUser, getCachedData, getPermissionData, checkPermission;
    private Object api;
    private boolean luckPerms;
    private boolean warned;

    StaffCheck(String staffNode, int staffLevel, String adminNode, int adminLevel, Consumer<String> log) {
        this.staffNode = staffNode; this.staffLevel = staffLevel; this.adminNode = adminNode; this.adminLevel = adminLevel; this.log = log;
    }

    /** Call once the server is up (LuckPerms registers its API at server start). */
    void init() {
        try {
            Class<?> provider = Class.forName("net.luckperms.api.LuckPermsProvider");
            api = provider.getMethod("get").invoke(null);
            Class<?> lp = Class.forName("net.luckperms.api.LuckPerms");
            Class<?> userManager = Class.forName("net.luckperms.api.model.user.UserManager");
            Class<?> user = Class.forName("net.luckperms.api.model.user.User");
            Class<?> cached = Class.forName("net.luckperms.api.cacheddata.CachedDataManager");
            Class<?> permData = Class.forName("net.luckperms.api.cacheddata.CachedPermissionData");
            getUserManager = lp.getMethod("getUserManager");
            getUser = userManager.getMethod("getUser", UUID.class);
            getCachedData = user.getMethod("getCachedData");
            getPermissionData = cached.getMethod("getPermissionData");
            checkPermission = permData.getMethod("checkPermission", String.class);
            luckPerms = true;
            log.accept("permissions: LuckPerms found; '" + staffNode + "' = staff, '" + adminNode + "' = admin; operators level " + staffLevel + "+ / " + adminLevel + "+ are the fallback");
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            luckPerms = false;
            log.accept("permissions: LuckPerms API not available (" + e.getClass().getSimpleName() + "); staff = operator level " + staffLevel + "+, admin = level " + adminLevel + "+");
        }
    }

    /** Staff: may use every /forensics command and the panel. Admins are always staff too. */
    boolean isStaff(ServerPlayer p) { return isAdmin(p) || has(p, staffNode, staffLevel); }

    /** Admin: staff plus managing other people's panel access. */
    boolean isAdmin(ServerPlayer p) { return has(p, adminNode, adminLevel); }

    private boolean has(ServerPlayer p, String node, int fallbackLevel) {
        if (luckPerms) {
            try {
                Object um = getUserManager.invoke(api);
                Object u = getUser.invoke(um, p.getUUID());
                if (u != null) {
                    Object pd = getPermissionData.invoke(getCachedData.invoke(u));
                    String result = String.valueOf(checkPermission.invoke(pd, node)); // Tristate: TRUE / FALSE / UNDEFINED
                    if (result.equals("TRUE")) return true;
                    if (result.equals("FALSE")) return false;
                }
            } catch (ReflectiveOperationException | RuntimeException e) {
                if (!warned) { warned = true; log.accept("permissions: LuckPerms lookup failed (" + e.getClass().getSimpleName() + "); using operator levels"); }
            }
        }
        return p.hasPermissions(fallbackLevel);
    }
}
