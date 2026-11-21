package com.fjornlabs.crashforensics.command;

import com.fjornlabs.crashforensics.incident.DiscordService;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.Component;

import java.util.List;

/** /forensics discord status | test. The test waits for Discord, so it runs on its own thread and answers on the server thread. */
final class DiscordCommand {
    private DiscordCommand() {}

    static LiteralArgumentBuilder<CommandSourceStack> build(ForensicsServices s, List<HelpEntry> help) {
        help.add(new HelpEntry("/forensics discord status", "Is the Discord bot set up and working", Perms.staff(s)));
        help.add(new HelpEntry("/forensics discord test", "Check the bot token and send a test message to each Discord channel", Perms.staff(s)));
        help.add(new HelpEntry("/forensics discord reload", "Apply changes made to crash-forensics/discord.json", Perms.staff(s)));
        help.add(new HelpEntry("/forensics discord digest", "Send the daily/weekly summary now", Perms.staff(s)));
        return Commands.literal("discord").requires(Perms.staff(s))
                .then(Commands.literal("status").executes(ctx -> {
                    DiscordService d = s.discord();
                    ctx.getSource().sendSuccess(() -> Component.literal(d == null ? "Discord: not available (the mod is not active)." : d.statusLine()), false);
                    String invite = d == null ? null : d.inviteUrl();
                    if (invite != null) ctx.getSource().sendSuccess(() -> Component.literal("Invite the bot: ").append(Component.literal(invite)
                            .withStyle(st -> st.withUnderlined(true).withClickEvent(new net.minecraft.network.chat.ClickEvent(net.minecraft.network.chat.ClickEvent.Action.OPEN_URL, invite)))), false);
                    return 1;
                }))
                .then(Commands.literal("reload").executes(ctx -> {
                    String line = s.reloadDiscord();
                    ctx.getSource().sendSuccess(() -> Component.literal("discord.json reloaded. " + line), true);
                    return 1;
                }))
                .then(Commands.literal("digest").executes(ctx -> {
                    DiscordService d = s.discord();
                    boolean ok = d != null && d.sendDigestNow();
                    if (ok) ctx.getSource().sendSuccess(() -> Component.literal("Digest sent."), true);
                    else ctx.getSource().sendFailure(Component.literal("The bot or the digest channel is not set up in crash-forensics/discord.json."));
                    return ok ? 1 : 0;
                }))
                .then(Commands.literal("test").executes(ctx -> {
                    DiscordService d = s.discord();
                    CommandSourceStack src = ctx.getSource();
                    if (d == null) { src.sendFailure(Component.literal("Discord is not available (the mod is not active).")); return 0; }
                    src.sendSuccess(() -> Component.literal("Checking the bot and channels..."), false);
                    Thread t = new Thread(() -> {
                        JsonObject r = d.test();
                        src.getServer().execute(() -> {
                            if (r.get("lines") instanceof com.google.gson.JsonArray lines)
                                for (JsonElement l : lines) src.sendSuccess(() -> Component.literal(l.getAsString()), false);
                            if (r.has("ok") && !r.get("ok").getAsBoolean())
                                src.sendSuccess(() -> Component.literal("Set the bot up in crash-forensics/discord.json, then run /forensics discord reload."), false);
                        });
                    }, "CrashForensics-DiscordTest");
                    t.setDaemon(true);
                    t.start();
                    return 1;
                }));
    }
}
