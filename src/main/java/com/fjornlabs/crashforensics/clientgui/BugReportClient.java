package com.fjornlabs.crashforensics.clientgui;

import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.ChatScreen;
import net.minecraft.commands.Commands;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientCommandsEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.common.NeoForge;

/**
 * The in-game bug report: the client command /bugreport [text] (it takes over the server command of the same name) and a
 * key ("Report a problem", unbound by default; set it in Controls). Both open {@link BugReportScreen}, where the player can
 * add their own pictures. Client only.
 */
public final class BugReportClient {
    private static final KeyMapping KEY = new KeyMapping("key.crashforensics.bugreport", InputConstants.UNKNOWN.getValue(), "key.categories.crashforensics");

    /**
     * Ticks left before the window opens (the chat closes first); -1 = nothing pending.
     */
    private static int countdown = -1;
    private static String prefill = "";

    private BugReportClient() {
    }

    public static void init(IEventBus modBus) {
        modBus.addListener((RegisterKeyMappingsEvent e) -> e.register(KEY));
        NeoForge.EVENT_BUS.addListener(BugReportClient::onCommands);
        NeoForge.EVENT_BUS.addListener(BugReportClient::onTick);
    }

    private static void onCommands(RegisterClientCommandsEvent e) {
        e.getDispatcher().register(Commands.literal("bugreport")
                .executes(ctx -> {
                    start("");
                    return 1;
                })
                .then(Commands.argument("text", StringArgumentType.greedyString()).executes(ctx -> {
                    start(StringArgumentType.getString(ctx, "text"));
                    return 1;
                })));
    }

    private static void onTick(ClientTickEvent.Post e) {
        Minecraft mc = Minecraft.getInstance();
        if (countdown < 0 && mc.screen == null && mc.player != null && KEY.consumeClick()) start("");
        if (countdown < 0) return;
        if (countdown-- > 0) return;
        countdown = -1;
        if (mc.player != null && (mc.screen == null || mc.screen instanceof ChatScreen))
            mc.setScreen(new BugReportScreen(prefill));
    }

    private static void start(String text) {
        if (Minecraft.getInstance().player == null) return;
        prefill = text == null ? "" : text;
        countdown = 1;
    }
}
