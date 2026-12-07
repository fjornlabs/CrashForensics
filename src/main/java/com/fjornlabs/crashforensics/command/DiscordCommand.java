package com.fjornlabs.crashforensics.command;

import com.fjornlabs.crashforensics.incident.DiscordService;
import com.fjornlabs.crashforensics.mc.Chat;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.mojang.brigadier.builder.LiteralArgumentBuilder;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;

import java.util.List;

/**
 * /forensics discord test | digest [day|week]. The test waits for Discord, so it runs on its own thread and answers on the server thread.
 */
final class DiscordCommand {
    private DiscordCommand() {
    }

    static LiteralArgumentBuilder<CommandSourceStack> build(ForensicsServices s, List<HelpEntry> help) {
        help.add(new HelpEntry("/forensics discord test", "Check the bot token and send a test message to each Discord channel", Perms.staff(s)));
        help.add(new HelpEntry("/forensics discord digest [day|week]", "Send the summary of the last day or week to Discord now", Perms.staff(s)));
        return Commands.literal("discord").requires(Perms.staff(s))
                .then(Commands.literal("digest")
                        .executes(ctx -> digest(ctx.getSource(), s, 7))
                        .then(Commands.literal("day").executes(ctx -> digest(ctx.getSource(), s, 1)))
                        .then(Commands.literal("week").executes(ctx -> digest(ctx.getSource(), s, 7))))
                .then(Commands.literal("test").executes(ctx -> {
                    DiscordService d = s.discord();
                    CommandSourceStack src = ctx.getSource();
                    if (d == null) {
                        src.sendFailure(Chat.line(Chat.Tone.ERROR, "Discord is not available (the mod is not active)."));
                        return 0;
                    }
                    src.sendSuccess(() -> Chat.line(Chat.Tone.INFO, "Checking the bot and channels..."), false);
                    Thread t = new Thread(() -> {
                        JsonObject r = d.test();
                        src.getServer().execute(() -> {
                            if (r.get("lines") instanceof JsonArray lines)
                                for (JsonElement l : lines)
                                    src.sendSuccess(() -> Chat.text(Chat.lookOf(l.getAsString()), " " + l.getAsString()), false);
                            if (r.has("ok") && !r.get("ok").getAsBoolean())
                                src.sendSuccess(() -> Chat.text(Chat.Tone.WARN, " Set the bot up in crash-forensics/discord.json, then run /forensics reload (or use the panel's Settings)."), false);
                        });
                    }, "CrashForensics-DiscordTest");
                    t.setDaemon(true);
                    t.start();
                    return 1;
                }));
    }

    private static int digest(CommandSourceStack src, ForensicsServices s, int days) {
        DiscordService d = s.discord();
        boolean ok = d != null && d.sendDigest(days);
        if (ok)
            src.sendSuccess(() -> Chat.line(Chat.Tone.OK, "Summary of the last " + (days == 1 ? "24 hours" : "7 days") + " sent to Discord."), true);
        else
            src.sendFailure(Chat.line(Chat.Tone.ERROR, "The bot or the summary channel is not set up (panel Settings, Discord)."));
        return ok ? 1 : 0;
    }
}
