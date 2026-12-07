package com.fjornlabs.crashforensics.net;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

import java.util.function.Consumer;

/**
 * Staff ask a player for their log (the panel's "Ask the player for their log"): the server sends the incident ID and a
 * one-time request code; the player's game shows a "Send my log" link, which uploads latest.log with that code. Optional
 * channel: players without the mod are simply not asked this way.
 */
public record AskLog(String code, String request) implements CustomPacketPayload {
    public static final Type<AskLog> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath("crashforensics", "ask_log"));
    public static final StreamCodec<FriendlyByteBuf, AskLog> CODEC = StreamCodec.composite(
            ByteBufCodecs.stringUtf8(16), AskLog::code, ByteBufCodecs.stringUtf8(64), AskLog::request, AskLog::new);

    /** Set by the client part (client thread). */
    public static volatile Consumer<AskLog> onAsk;

    @Override
    public Type<? extends CustomPacketPayload> type() {
        return TYPE;
    }
}
