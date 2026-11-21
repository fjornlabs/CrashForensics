package com.fjornlabs.crashforensics;

import com.fjornlabs.crashforensics.client.ClientCompanion;
import com.fjornlabs.crashforensics.mc.ForensicsEvents;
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
        // No registries and no network payloads, so players without the mod can join.
        // The same jar does both jobs: on a dedicated server it records incidents (and runs the panel); on a client it
        // only runs the optional crash-upload companion. The server part must NOT start inside a player's singleplayer game.
        // VERIFY in the 1.21.1 MDK: FMLEnvironment.dist is a public static field (later versions changed it to a method).
        if (FMLEnvironment.dist == Dist.CLIENT) {
            ClientCompanion.init(modEventBus);
        } else {
            NeoForge.EVENT_BUS.register(new ForensicsEvents());
        }
    }
}
