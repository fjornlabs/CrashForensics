package com.fjornlabs.crashforensics.clientgui;

import com.fjornlabs.crashforensics.CrashForensics;
import com.fjornlabs.crashforensics.client.ActionLog;
import com.fjornlabs.crashforensics.client.ClientCompanion;
import com.fjornlabs.crashforensics.client.ClientConfig;
import com.fjornlabs.crashforensics.client.CrashCollector;
import com.fjornlabs.crashforensics.client.UploadClient;
import com.fjornlabs.crashforensics.mc.Chat;
import com.fjornlabs.crashforensics.net.AskLog;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.commands.Commands;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.common.NeoForge;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Staff asked for this player's log: a chat line with a "Send my log" link. The link runs /cfsendlog (a command of this
 * game only, never sent to the server), which uploads latest.log (personal details removed) and the recent keybinds and
 * screens with the server's one-time request code. Only codes the server actually sent are accepted. Client only.
 */
public final class AskedLogClient {
    private static final Map<String, String> offered = new ConcurrentHashMap<>();   // request -> incident ID

    private AskedLogClient() {
    }

    public static void init() {
        AskLog.onAsk = a -> Minecraft.getInstance().execute(() -> show(a));
        NeoForge.EVENT_BUS.addListener(AskedLogClient::onCommands);
    }

    private static void show(AskLog a) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || !a.request().matches("[A-Za-z0-9_-]{8,64}")) return;
        offered.put(a.request(), a.code());
        Component link = Component.literal("[Send my log]").withStyle(st -> st.withColor(ChatFormatting.GREEN).withBold(true)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, "/cfsendlog " + a.request()))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("Sends your latest.log (personal details removed) and your recent keybinds to the staff"))));
        mc.player.displayClientMessage(Chat.line(Chat.Tone.WARN, "Staff ask for your game log for " + a.code() + ". ").append(link), false);
    }

    private static void onCommands(RegisterClientCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("cfsendlog").then(Commands.argument("request", StringArgumentType.word()).executes(ctx -> {
            send(StringArgumentType.getString(ctx, "request"));
            return 1;
        })));
    }

    private static void send(String request) {
        Minecraft mc = Minecraft.getInstance();
        String code = offered.remove(request);
        if (mc.player == null) return;
        if (code == null) {
            mc.player.displayClientMessage(Chat.line(Chat.Tone.ERROR, "That request is not known (already sent?)."), false);
            return;
        }
        ClientConfig cfg = ClientCompanion.uploadConfig();
        if (cfg == null) {
            mc.player.displayClientMessage(Chat.line(Chat.Tone.ERROR, "Your game cannot send logs (the CrashForensics client settings are not filled in). Post latest.log in a ticket instead."), false);
            return;
        }
        String name = mc.getUser().getName(), uuid = mc.getUser().getProfileId().toString();
        mc.player.displayClientMessage(Chat.line(Chat.Tone.INFO, "Sending your log for " + code + "..."), false);
        Thread t = new Thread(() -> {
            JsonObject body = new JsonObject();
            JsonObject p = new JsonObject();
            p.addProperty("name", name);
            p.addProperty("uuid", uuid);
            body.add("player", p);
            body.addProperty("request", request);
            JsonArray files = new JsonArray();
            for (CrashCollector.File f : new CrashCollector.File[]{CrashCollector.liveLog(FMLPaths.GAMEDIR.get(), cfg.maxUploadKb * 1000), ActionLog.current()}) {
                if (f == null) continue;
                JsonObject j = new JsonObject();
                j.addProperty("name", f.name());
                j.addProperty("kind", f.kind());
                j.addProperty("text", f.text());
                files.add(j);
            }
            body.add("files", files);
            UploadClient.Result r = UploadClient.send(cfg, UploadClient.askedLogEndpoint(cfg.apiUrl), body);
            if (!r.ok()) CrashForensics.LOGGER.warn("[CrashForensics] the log staff asked for was not sent: {}", r.message());
            mc.execute(() -> {
                if (mc.player != null)
                    mc.player.displayClientMessage(r.ok() ? Chat.line(Chat.Tone.OK, r.message()) : Chat.line(Chat.Tone.ERROR, "Not sent: " + r.message()), false);
            });
        }, "CrashForensics-AskedLog");
        t.setDaemon(true);
        t.start();
    }
}
