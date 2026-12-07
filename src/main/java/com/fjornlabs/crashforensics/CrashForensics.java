package com.fjornlabs.crashforensics;

import com.fjornlabs.crashforensics.client.ClientCompanion;
import com.fjornlabs.crashforensics.clientgui.ActionRecorder;
import com.fjornlabs.crashforensics.clientgui.AskedLogClient;
import com.fjornlabs.crashforensics.clientgui.BugReportClient;
import com.fjornlabs.crashforensics.mc.ForensicsEvents;
import com.fjornlabs.crashforensics.net.MyReports;
import com.mojang.logging.LogUtils;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.fml.loading.FMLEnvironment;
import net.neoforged.neoforge.common.NeoForge;
import org.slf4j.Logger;

@Mod(CrashForensics.MODID)
public class CrashForensics {
    public static final String MODID = "crashforensics";
    public static final Logger LOGGER = LogUtils.getLogger();

    public CrashForensics(IEventBus modEventBus) {
        // No registries, and only optional network payloads (the "My bug reports" list), so players without the mod can join.
        modEventBus.addListener(MyReports::register);
        // The same jar does both jobs: on a dedicated server it records incidents (and runs the panel); on a client it
        // only runs the optional crash-upload companion. The server part must NOT start inside a player's singleplayer game.
        if (FMLEnvironment.dist == Dist.CLIENT) {
            ClientCompanion.init(modEventBus);
            BugReportClient.init(modEventBus);
            ActionRecorder.init();
            AskedLogClient.init();
        } else {
            ForensicsEvents events = new ForensicsEvents();
            NeoForge.EVENT_BUS.register(events);
            NeoForge.EVENT_BUS.register(events.actionWatch());
        }
    }
}
