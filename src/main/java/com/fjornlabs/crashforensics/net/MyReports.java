package com.fjornlabs.crashforensics.net;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.level.ServerPlayer;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.network.registration.PayloadRegistrar;

import java.util.function.Consumer;

/**
 * "My bug reports" in the report window: the game asks the server over its own connection (so the server knows exactly
 * who asks and only answers with that player's reports), the server answers with a small JSON text. Both channels are
 * optional: players without the mod, and servers without it, still connect; the button is then off.
 */
public final class MyReports {
    private MyReports() {
    }

    public record Request() implements CustomPacketPayload {
        public static final Type<Request> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath("crashforensics", "my_reports"));
        public static final StreamCodec<FriendlyByteBuf, Request> CODEC = StreamCodec.unit(new Request());

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /**
     * {reports: [{code, timeMs, status, text, fix?}], total} or {error}. At most 32 KB.
     */
    public record Answer(String json) implements CustomPacketPayload {
        public static final Type<Answer> TYPE = new Type<>(ResourceLocation.fromNamespaceAndPath("crashforensics", "my_reports_answer"));
        public static final StreamCodec<FriendlyByteBuf, Answer> CODEC = ByteBufCodecs.stringUtf8(32_768).map(Answer::new, Answer::json).cast();

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return TYPE;
        }
    }

    /**
     * Set by the server part while it runs (server thread).
     */
    public static volatile Consumer<ServerPlayer> onRequest;
    /**
     * Set by the open "My reports" screen (client thread).
     */
    public static volatile Consumer<String> onAnswer;

    public static void register(RegisterPayloadHandlersEvent e) {
        PayloadRegistrar r = e.registrar("1").optional();
        r.playToServer(Request.TYPE, Request.CODEC, (p, ctx) -> {
            Consumer<ServerPlayer> h = onRequest;
            if (h != null && ctx.player() instanceof ServerPlayer sp) h.accept(sp);
        });
        r.playToClient(Answer.TYPE, Answer.CODEC, (p, ctx) -> {
            Consumer<String> h = onAnswer;
            if (h != null) h.accept(p.json());
        });
        r.playToClient(AskLog.TYPE, AskLog.CODEC, (p, ctx) -> {
            Consumer<AskLog> h = AskLog.onAsk;
            if (h != null) h.accept(p);
        });
    }
}
