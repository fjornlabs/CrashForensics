package com.fjornlabs.crashforensics.mc;

import net.minecraft.ChatFormatting;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The look of every chat message the mod sends (server and client): a "[CrashForensics]" tag, the text in the colour of
 * its tone, and incident IDs (CF-XXXXXX) in bold yellow that copy themselves when clicked. Text from IncidentService and
 * friends is plain (no Minecraft classes there); it is styled here. Section signs are removed, so nothing can inject its
 * own formatting.
 */
public final class Chat {
    private Chat() {
    }

    /**
     * The colour of a message's text.
     */
    public enum Tone {
        INFO(ChatFormatting.GRAY), OK(ChatFormatting.GREEN), WARN(ChatFormatting.YELLOW), ERROR(ChatFormatting.RED), PLAIN(ChatFormatting.WHITE);
        final ChatFormatting color;

        Tone(ChatFormatting c) {
            color = c;
        }
    }

    private static final Pattern ID = Pattern.compile("CF-[0-9A-HJKMNP-TV-Z]{6}");
    private static final String TAG = "[CrashForensics]";

    /**
     * "[CrashForensics] " in the mod's colours.
     */
    public static MutableComponent tag() {
        return Component.literal("[").withStyle(ChatFormatting.DARK_GRAY)
                .append(Component.literal("CrashForensics").withStyle(ChatFormatting.GOLD))
                .append(Component.literal("] ").withStyle(ChatFormatting.DARK_GRAY));
    }

    /**
     * A whole message: the tag, then the text (a leading "[CrashForensics]" in the text is dropped: the tag replaces it).
     */
    public static MutableComponent line(Tone tone, String text) {
        String t = text == null ? "" : text.strip();
        if (t.startsWith(TAG)) t = t.substring(TAG.length()).strip();
        return tag().append(text(tone, t));
    }

    /**
     * Text in the tone's colour, with incident IDs bold and copyable; no tag.
     */
    public static MutableComponent text(Tone tone, String text) {
        String t = text == null ? "" : text.replace("§", "");
        MutableComponent out = Component.empty();
        Matcher m = ID.matcher(t);
        int at = 0;
        while (m.find()) {
            if (m.start() > at) out.append(Component.literal(t.substring(at, m.start())).withStyle(tone.color));
            out.append(id(m.group()));
            at = m.end();
        }
        if (at < t.length()) out.append(Component.literal(t.substring(at)).withStyle(tone.color));
        return out;
    }

    /**
     * One incident ID: bold yellow, click copies it.
     */
    public static MutableComponent id(String code) {
        return Component.literal(code).withStyle(st -> st.withColor(ChatFormatting.YELLOW).withBold(true)
                .withClickEvent(new ClickEvent(ClickEvent.Action.COPY_TO_CLIPBOARD, code))
                .withHoverEvent(new HoverEvent(HoverEvent.Action.SHOW_TEXT, Component.literal("Click to copy " + code))));
    }

    /**
     * A guess of the tone of a status line written for people (reload results, Discord test lines).
     */
    public static Tone lookOf(String line) {
        String l = line == null ? "" : line.toLowerCase(Locale.ROOT);
        if (l.contains("failed") || l.contains("could not") || l.contains("refused") || l.contains("error") || l.contains("not valid") || l.contains("does not look"))
            return Tone.ERROR;
        if (l.startsWith("no ") || l.contains("not set") || l.contains("warning") || l.contains("ignored") || l.contains("needs a restart"))
            return Tone.WARN;
        if (l.contains(" ok") || l.contains("sent") || l.contains("reloaded") || l.contains("applied") || l.contains("loaded"))
            return Tone.OK;
        return Tone.INFO;
    }

    /**
     * A "Label: value" line: the label grey, the value in the tone (IDs styled). Indented one space, no tag.
     */
    public static MutableComponent field(String label, Tone tone, String value) {
        return Component.literal(" " + label + ": ").withStyle(ChatFormatting.GRAY).append(text(tone, value));
    }
}
