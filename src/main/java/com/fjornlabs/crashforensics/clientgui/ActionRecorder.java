package com.fjornlabs.crashforensics.clientgui;

import com.fjornlabs.crashforensics.client.ActionLog;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.neoforged.neoforge.client.event.InputEvent;
import net.neoforged.neoforge.client.event.ScreenEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.lwjgl.glfw.GLFW;

/**
 * Feeds ActionLog: the keybinds a player presses while playing (only keys bound to an action, and only with no screen
 * open, so typing in chat or a sign is never seen) and the screens they open and close. Client only.
 */
public final class ActionRecorder {
    private ActionRecorder() {
    }

    public static void init() {
        NeoForge.EVENT_BUS.addListener(ActionRecorder::onKey);
        NeoForge.EVENT_BUS.addListener(ActionRecorder::onMouse);
        NeoForge.EVENT_BUS.addListener(ActionRecorder::onOpen);
        NeoForge.EVENT_BUS.addListener(ActionRecorder::onClose);
    }

    private static boolean playing() {
        Minecraft mc = Minecraft.getInstance();
        return ActionLog.enabled() && mc.player != null && mc.screen == null;
    }

    private static void onKey(InputEvent.Key e) {
        if (e.getAction() != GLFW.GLFW_PRESS || !playing()) return;
        for (KeyMapping km : Minecraft.getInstance().options.keyMappings)
            if (km.matches(e.getKey(), e.getScanCode())) ActionLog.add("pressed " + name(km));
    }

    private static void onMouse(InputEvent.MouseButton.Pre e) {
        if (e.getAction() != GLFW.GLFW_PRESS || !playing()) return;
        for (KeyMapping km : Minecraft.getInstance().options.keyMappings)
            if (km.matchesMouse(e.getButton())) ActionLog.add("pressed " + name(km));
    }

    private static String name(KeyMapping km) {
        return Component.translatable(km.getName()).getString() + " (" + km.getTranslatedKeyMessage().getString() + ")";
    }

    private static void onOpen(ScreenEvent.Opening e) {
        if (ActionLog.enabled() && e.getNewScreen() != null && Minecraft.getInstance().player != null)
            ActionLog.add("opened " + screen(e.getNewScreen()));
    }

    private static void onClose(ScreenEvent.Closing e) {
        if (ActionLog.enabled() && Minecraft.getInstance().player != null) ActionLog.add("closed " + screen(e.getScreen()));
    }

    /** The screen's title when it has one ("Chest", "Crafting"), else its class name ("ChatScreen"). */
    private static String screen(Screen s) {
        String title = s.getTitle() == null ? "" : s.getTitle().getString().strip();
        String cls = s.getClass().getSimpleName();
        if (title.length() > 60) title = title.substring(0, 60);
        return title.isEmpty() ? cls : title + " (" + cls + ")";
    }
}
