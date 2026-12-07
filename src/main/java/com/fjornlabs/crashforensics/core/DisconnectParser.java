package com.fjornlabs.crashforensics.core;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Parses the three "lost connection" formats seen in the real server logs (MC 1.21.1):
 * <pre>
 * PLAY   (ServerGamePacketListenerImpl):          Name lost connection: reason
 * LOGIN  (ServerLoginPacketListenerImpl):         Name (/ip:port) lost connection: reason   |   /ip:port lost connection: reason
 * CONFIG (ServerConfigurationPacketListenerImpl): com.mojang.authlib.GameProfile@hash[id=UUID,name=Name,properties={...},legacy=false] lost connection: reason
 * </pre>
 * Uses indexOf instead of one big regex because the CONFIG format contains kilobytes of base64.
 */
public final class DisconnectParser {
    public enum Phase {PLAY, CONFIG, LOGIN}

    public record Disconnect(Phase phase, String name, String uuid, String reason) {
    }

    public static final String LOGGER_PLAY = "net.minecraft.server.network.ServerGamePacketListenerImpl";
    public static final String LOGGER_CONFIG = "net.minecraft.server.network.ServerConfigurationPacketListenerImpl";
    public static final String LOGGER_LOGIN = "net.minecraft.server.network.ServerLoginPacketListenerImpl";

    private static final String MARK = " lost connection: ";
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_.\\-]{1,32}");
    private static final Pattern UUID_RE =
            Pattern.compile("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");

    private DisconnectParser() {
    }

    public static boolean isDisconnectLogger(String logger) {
        return LOGGER_PLAY.equals(logger) || LOGGER_CONFIG.equals(logger) || LOGGER_LOGIN.equals(logger);
    }

    public static Optional<Disconnect> parse(String logger, String message) {
        if (logger == null || message == null) return Optional.empty();
        Phase phase;
        switch (logger) {
            case LOGGER_PLAY -> phase = Phase.PLAY;
            case LOGGER_CONFIG -> phase = Phase.CONFIG;
            case LOGGER_LOGIN -> phase = Phase.LOGIN;
            default -> {
                return Optional.empty();
            }
        }
        int idx = message.indexOf(MARK);
        if (idx < 0) return Optional.empty();
        String prefix = message.substring(0, idx);
        String reason = message.substring(idx + MARK.length()).strip();

        String name = null;
        String uuid = null;
        switch (phase) {
            case PLAY -> {
                if (!NAME.matcher(prefix).matches()) return Optional.empty();
                name = prefix;
            }
            case LOGIN -> {
                int p = prefix.indexOf(" (/");
                if (p > 0) {
                    String n = prefix.substring(0, p);
                    if (NAME.matcher(n).matches()) name = n;
                }
            }
            case CONFIG -> {
                int i = prefix.indexOf("[id=");
                if (i >= 0) {
                    int e = prefix.indexOf(',', i);
                    if (e > i + 4) {
                        String u = prefix.substring(i + 4, e);
                        if (UUID_RE.matcher(u).matches()) uuid = u;
                    }
                    int n = prefix.indexOf(",name=", i);
                    if (n >= 0) {
                        int ne = prefix.indexOf(',', n + 6);
                        if (ne < 0) ne = prefix.indexOf(']', n + 6);
                        if (ne > n + 6) {
                            String nm = prefix.substring(n + 6, ne);
                            if (NAME.matcher(nm).matches()) name = nm;
                        }
                    }
                }
            }
        }
        return Optional.of(new Disconnect(phase, name, uuid, reason));
    }
}
