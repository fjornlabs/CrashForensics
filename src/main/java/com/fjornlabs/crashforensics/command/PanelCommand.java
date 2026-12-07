package com.fjornlabs.crashforensics.command;

import com.fjornlabs.crashforensics.core.AuditLog;

import com.fjornlabs.crashforensics.CrashForensics;
import com.fjornlabs.crashforensics.core.ForensicsConfig;
import com.fjornlabs.crashforensics.mc.Chat;
import com.fjornlabs.crashforensics.panel.LinkStore;
import com.mojang.brigadier.arguments.StringArgumentType;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.server.level.ServerPlayer;

import java.time.Instant;
import java.util.List;
import java.util.function.Predicate;

/**
 * /forensics panel              your long-lasting personal link (making a new one replaces the old one)
 * /forensics panel revoke       end your link
 * /forensics panel revoke <player> | list    admin only: manage other staff
 * /forensics panel info         address and where the shared token is
 */
final class PanelCommand {
    private PanelCommand() {
    }

    static LiteralArgumentBuilder<CommandSourceStack> build(ForensicsServices s, List<HelpEntry> help) {
        Predicate<CommandSourceStack> staff = Perms.helper(s);   // helpers get a panel link too (the panel limits what they may do)
        Predicate<CommandSourceStack> admin = Perms.admin(s);
        help.add(new HelpEntry("/forensics panel", "Get your personal, long-lasting panel link (teleport buttons act as you)", staff));
        help.add(new HelpEntry("/forensics panel revoke", "End your personal panel link", staff));
        help.add(new HelpEntry("/forensics panel info", "Panel address and where the shared token is", staff));
        help.add(new HelpEntry("/forensics panel revoke <player>", "End another staff member's panel link", admin));
        help.add(new HelpEntry("/forensics panel list", "Show who has personal links", admin));
        return Commands.literal("panel").requires(staff)
                .executes(ctx -> open(ctx.getSource(), s))
                .then(Commands.literal("revoke")
                        .executes(ctx -> {
                            if (!(ctx.getSource().getEntity() instanceof ServerPlayer p)) {
                                reply(ctx.getSource(), "Only players have a personal link. Use /forensics panel revoke <player>.");
                                return 0;
                            }
                            LinkStore st = s.links();
                            boolean had = st != null && st.revoke(p.getUUID());
                            reply(ctx.getSource(), had ? "Your personal panel link was ended." : "You had no personal panel link.");
                            return 1;
                        })
                        .then(Commands.argument("player", StringArgumentType.word()).requires(admin).executes(ctx -> {
                            String name = StringArgumentType.getString(ctx, "player");
                            LinkStore st = s.links();
                            int n = st == null ? 0 : st.revokeByName(name);
                            CrashForensics.LOGGER.info("[CrashForensics] panel link of {} revoked by {} ({} link(s))", name, ctx.getSource().getTextName(), n);
                            AuditLog.note(ctx.getSource().getTextName(), "game", "link-revoke", name, n + " link(s)");
                            reply(ctx.getSource(), n > 0 ? "Ended " + n + " panel link(s) for " + name + "." : "No panel link found for " + name + ".");
                            return n > 0 ? 1 : 0;
                        })))
                .then(Commands.literal("list").requires(admin).executes(ctx -> {
                    LinkStore st = s.links();
                    List<LinkStore.LinkInfo> all = st == null ? List.of() : st.links();
                    if (all.isEmpty()) {
                        reply(ctx.getSource(), "Nobody has a personal panel link.");
                        return 0;
                    }
                    for (LinkStore.LinkInfo l : all) {
                        reply(ctx.getSource(), l.name() + ": made " + day(l.createdMs()) + ", last used " + (l.lastUsedMs() > 0 ? day(l.lastUsedMs()) : "never")
                                + (l.expiresMs() > 0 ? ", expires " + day(l.expiresMs()) : ", never expires"));
                    }
                    return all.size();
                }))
                .then(Commands.literal("info").executes(ctx -> {
                    int port = s.panelPort();
                    reply(ctx.getSource(), port < 0
                            ? "The panel is off (panelEnabled in config.json, or its port was busy; see the log)."
                            : "Panel: " + baseUrl(s, port) + "/   Tokens in crash-forensics/tokens.json: panelToken (shared, staff rights), adminToken (admin rights). Neither can teleport.");
                    return 1;
                }));
    }

    private static int open(CommandSourceStack src, ForensicsServices s) {
        if (!(src.getEntity() instanceof ServerPlayer p)) {
            reply(src, "Only players can make a personal link. See /forensics panel info.");
            return 0;
        }
        LinkStore st = s.links();
        int port = s.panelPort();
        if (st == null || port < 0) {
            reply(src, "The panel is off (see /forensics panel info).");
            return 0;
        }
        ForensicsConfig cfg = s.config();
        String name = p.getGameProfile().getName();
        String token = st.create(p.getUUID(), name, cfg.panelLongLinkDays);
        String url = baseUrl(s, port) + "/#session=" + token; // the part after # never reaches any server log
        CrashForensics.LOGGER.info("[CrashForensics] personal panel link made for {}", name);
        reply(src, "Your personal panel link" + (cfg.panelLongLinkDays > 0 ? " (valid " + cfg.panelLongLinkDays + " days)" : " (no expiry)")
                + ". Bookmark it and do not share it: whoever has it can teleport as you. A new /forensics panel replaces it; /forensics panel revoke ends it.");
        src.sendSuccess(() -> Component.literal(url).withStyle(st2 -> st2.withColor(ChatFormatting.AQUA).withUnderlined(true)
                .withClickEvent(new ClickEvent(ClickEvent.Action.OPEN_URL, url))), false);
        if (cfg.panelPublicUrl.isBlank())
            reply(src, "Note: the link uses 127.0.0.1, which only works on the server machine. Set panelPublicUrl in config.json to your public address (and forward port " + port + ").");
        if (!s.panelTls())
            reply(src, "Note: the panel is plain HTTP, so this link can be read by anyone on the network path. See panelTlsKeystore for HTTPS.");
        return 1;
    }

    private static String baseUrl(ForensicsServices s, int port) {
        ForensicsConfig cfg = s.config();
        return cfg.panelPublicUrl.isBlank()
                ? (s.panelTls() ? "https" : "http") + "://" + (cfg.panelBind.equals("0.0.0.0") ? "127.0.0.1" : cfg.panelBind) + ":" + port
                : cfg.panelPublicUrl.replaceAll("/+$", "");
    }

    private static String day(long ms) {
        return Instant.ofEpochMilli(ms).toString().substring(0, 10);
    }

    private static void reply(CommandSourceStack src, String text) {
        Chat.Tone tone = text.startsWith("Note:") ? Chat.Tone.WARN : text.startsWith("The panel is off") || text.startsWith("Only players") ? Chat.Tone.ERROR : Chat.Tone.INFO;
        src.sendSuccess(() -> Chat.line(tone, text), false);
    }
}
