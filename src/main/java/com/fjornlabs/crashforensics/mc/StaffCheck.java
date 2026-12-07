package com.fjornlabs.crashforensics.mc;

import com.mojang.authlib.GameProfile;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.players.ServerOpListEntry;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.Set;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * Decides who counts as helper (panel: view, notes, logs, asking players for logs), staff (all /forensics commands and
 * every panel action) and admin (also other people's panel access). Each role includes the ones below it.
 * 1) If the LuckPerms API is present, its answer for the permission node wins when it is explicit (true or false).
 * The API is reached by reflection, so this mod has no dependency on LuckPerms and still loads without it.
 * 2) Otherwise (no LuckPerms, or the node is not set for that player) vanilla operator level decides.
 * NeoForge 1.21.1 has no permission-node API of its own; other permission mods are not supported, only LuckPerms or the op level.
 */
final class StaffCheck {
    private final String staffNode, adminNode, helperNode;
    private final int staffLevel, adminLevel, helperLevel;
    private final Consumer<String> log;
    private Method getUserManager, getUser, getCachedData, getPermissionData, checkPermission;
    private Object api;
    private boolean luckPerms;
    private boolean warned;

    StaffCheck(String helperNode, int helperLevel, String staffNode, int staffLevel, String adminNode, int adminLevel, Consumer<String> log) {
        this.helperNode = helperNode;
        this.helperLevel = helperLevel;
        this.staffNode = staffNode;
        this.staffLevel = staffLevel;
        this.adminNode = adminNode;
        this.adminLevel = adminLevel;
        this.log = log;
    }

    /**
     * Call once the server is up (LuckPerms registers its API at server start).
     */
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
            log.accept("permissions: LuckPerms found; '" + helperNode + "' = helper, '" + staffNode + "' = staff, '" + adminNode + "' = admin; operators level " + helperLevel + "+ / " + staffLevel + "+ / " + adminLevel + "+ are the fallback");
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            luckPerms = false;
            log.accept("permissions: LuckPerms API not available (" + e.getClass().getSimpleName() + "); helper = operator level " + helperLevel + "+, staff = level " + staffLevel + "+, admin = level " + adminLevel + "+");
        }
    }

    /**
     * Staff: may use every /forensics command and the panel. Admins are always staff too.
     */
    boolean isStaff(ServerPlayer p) {
        return isAdmin(p) || has(p, staffNode, staffLevel);
    }

    /**
     * Helper: may use the panel to look, add notes and logs and ask players for logs. Staff and admins are helpers too.
     */
    boolean isHelper(ServerPlayer p) {
        return isStaff(p) || has(p, helperNode, helperLevel);
    }

    /**
     * Admin: staff plus managing other people's panel access.
     */
    boolean isAdmin(ServerPlayer p) {
        return has(p, adminNode, adminLevel);
    }

    /**
     * True when LuckPerms decides (its answers are only known for online players).
     */
    /**
     * Sets a player's role in LuckPerms (only with LuckPerms): the CrashForensics nodes on their user, which win over
     * their groups and the op list. role: "admin", "staff", "helper", "none" (all three set to false, so not even
     * operators get in) or "auto" (the nodes removed: their groups or op level decide again). Runs in the background;
     * the future fails with the reason. The panel's role refresh picks the change up.
     */
    java.util.concurrent.CompletableFuture<Void> setRole(UUID player, String role) {
        if (!luckPerms) return java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("LuckPerms is not installed"));
        Map<String, Boolean> want = new LinkedHashMap<>();
        switch (role) {
            case "admin" -> want.put(adminNode, true);
            case "staff" -> {
                want.put(staffNode, true);
                want.put(adminNode, false);
            }
            case "helper" -> {
                want.put(helperNode, true);
                want.put(staffNode, false);
                want.put(adminNode, false);
            }
            case "none" -> {
                want.put(helperNode, false);
                want.put(staffNode, false);
                want.put(adminNode, false);
            }
            case "auto" -> {
            }
            default -> {
                return java.util.concurrent.CompletableFuture.failedFuture(new IllegalArgumentException("unknown role " + role));
            }
        }
        try {
            ClassLoader cl = api.getClass().getClassLoader();
            Class<?> holder = Class.forName("net.luckperms.api.model.PermissionHolder", true, cl);
            Class<?> nodeMap = Class.forName("net.luckperms.api.model.data.NodeMap", true, cl);
            Class<?> node = Class.forName("net.luckperms.api.node.Node", true, cl);
            Class<?> builder = Class.forName("net.luckperms.api.node.NodeBuilder", true, cl);
            Method data = holder.getMethod("data"), clear = nodeMap.getMethod("clear", java.util.function.Predicate.class),
                    add = nodeMap.getMethod("add", node), key = node.getMethod("getKey"), nb = node.getMethod("builder", String.class),
                    value = builder.getMethod("value", boolean.class), build = builder.getMethod("build");
            Set<String> ours = Set.of(helperNode, staffNode, adminNode);
            java.util.function.Consumer<Object> edit = user -> {
                try {
                    Object map = data.invoke(user);
                    // drop our nodes first (whatever value they had), then set the ones this role needs
                    clear.invoke(map, (java.util.function.Predicate<Object>) n -> {
                        try {
                            return ours.contains((String) key.invoke(n));
                        } catch (ReflectiveOperationException e) {
                            return false;
                        }
                    });
                    for (var e : want.entrySet()) add.invoke(map, build.invoke(value.invoke(nb.invoke(null, e.getKey()), e.getValue())));
                } catch (ReflectiveOperationException e) {
                    throw new IllegalStateException("LuckPerms refused the change: " + e.getClass().getSimpleName(), e);
                }
            };
            Object um = getUserManager.invoke(api);
            Method modify = Class.forName("net.luckperms.api.model.user.UserManager", true, cl).getMethod("modifyUser", UUID.class, java.util.function.Consumer.class);
            @SuppressWarnings("unchecked")
            java.util.concurrent.CompletableFuture<Void> f = (java.util.concurrent.CompletableFuture<Void>) modify.invoke(um, player, edit);
            return f;
        } catch (ReflectiveOperationException | LinkageError | RuntimeException e) {
            return java.util.concurrent.CompletableFuture.failedFuture(new IllegalStateException("LuckPerms could not be changed (" + e.getClass().getSimpleName() + ")"));
        }
    }

    boolean usesLuckPerms() {
        return luckPerms;
    }

    /**
     * Offline players: the vanilla op level from the server's op list (0 = not an operator).
     */
    static int opLevel(MinecraftServer server, UUID id, String name) {
        try {
            ServerOpListEntry e = server.getPlayerList().getOps().get(new GameProfile(id, name));
            return e == null ? 0 : e.getLevel();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /**
     * "admin", "staff" or "none" for a player who is not online, from the op list (LuckPerms cannot be asked offline).
     */
    String offlineRole(MinecraftServer server, UUID id, String name) {
        int lvl = opLevel(server, id, name);
        return lvl >= adminLevel ? "admin" : lvl >= staffLevel ? "staff" : lvl >= helperLevel ? "helper" : "none";
    }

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
                if (!warned) {
                    warned = true;
                    log.accept("permissions: LuckPerms lookup failed (" + e.getClass().getSimpleName() + "); using operator levels");
                }
            }
        }
        return p.hasPermissions(fallbackLevel);
    }
}
