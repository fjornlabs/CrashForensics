package com.fjornlabs.crashforensics.clientgui;

import com.fjornlabs.crashforensics.net.MyReports;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;
import net.neoforged.neoforge.network.PacketDistributor;

import java.util.ArrayList;
import java.util.List;

/**
 * "My bug reports": the player's own reports of the last 30 days with their status (new, staff looking at it, resolved
 * with the fix staff wrote for players, closed). Asked from the server over the game connection (see MyReports). Click an
 * ID to copy it. Scroll with the mouse wheel. Client only.
 */
final class MyReportsScreen extends Screen {
    private record Entry(String code, long timeMs, String status, String text, String fix) {
    }

    private static final int ROW_GAP = 8, PANEL_W = 400;
    private final Screen parent;
    private List<Entry> entries;            // null while loading
    private int total;
    private String error;
    private double scroll;
    private long askedAt;
    private Button refresh;
    private String copiedCode;
    private long copiedAt;

    MyReportsScreen(Screen parent) {
        super(Component.literal("My bug reports"));
        this.parent = parent;
    }

    static boolean available() {
        var c = Minecraft.getInstance().getConnection();
        return c != null && c.hasChannel(MyReports.Request.TYPE);
    }

    @Override
    protected void init() {
        int w = panelW(), x = (width - w) / 2;
        addRenderableWidget(Button.builder(CommonComponents.GUI_BACK, b -> onClose()).bounds(x, height - 30, 100, 20).build());
        refresh = addRenderableWidget(Button.builder(Component.literal("Refresh"), b -> ask()).bounds(x + w - 100, height - 30, 100, 20).build());
        MyReports.onAnswer = json -> Minecraft.getInstance().execute(() -> answer(json));
        if (entries == null && error == null) ask();
    }

    private int panelW() {
        return Math.min(PANEL_W, width - 30);
    }

    private void ask() {
        if (!available()) {
            error = "This server does not support it.";
            return;
        }
        if (System.currentTimeMillis() - askedAt < 3_000) return;
        askedAt = System.currentTimeMillis();
        entries = null;
        error = null;
        PacketDistributor.sendToServer(new MyReports.Request());
    }

    private void answer(String json) {
        try {
            JsonObject o = JsonParser.parseString(json).getAsJsonObject();
            if (o.has("error")) {
                error = o.get("error").getAsString();
                return;
            }
            List<Entry> list = new ArrayList<>();
            if (o.get("reports") instanceof JsonArray a) for (JsonElement e : a) {
                JsonObject r = e.getAsJsonObject();
                list.add(new Entry(str(r, "code"), r.has("timeMs") ? r.get("timeMs").getAsLong() : 0, str(r, "status"), str(r, "text"), r.has("fix") ? str(r, "fix") : null));
            }
            entries = list;
            total = o.has("total") ? o.get("total").getAsInt() : list.size();
            error = null;
        } catch (RuntimeException e) {
            error = "The server's answer could not be read.";
        }
    }

    @Override
    public void tick() {
        if (refresh != null) refresh.active = System.currentTimeMillis() - askedAt >= 3_000;
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partial) {
        super.render(g, mouseX, mouseY, partial);
        int w = panelW(), x = (width - w) / 2, top = 34, bottom = height - 40;
        g.drawCenteredString(font, title, width / 2, 10, 0xFFFFFF);
        g.drawCenteredString(font, Component.literal("Your reports of the last 30 days. Click an ID to copy it.").withStyle(ChatFormatting.GRAY), width / 2, 22, 0xAAAAAA);
        if (error != null) {
            g.drawCenteredString(font, Component.literal(error).withStyle(ChatFormatting.RED), width / 2, top + 20, 0xFF5555);
            return;
        }
        if (entries == null) {
            g.drawCenteredString(font, Component.literal("Loading...").withStyle(ChatFormatting.GRAY), width / 2, top + 20, 0xAAAAAA);
            return;
        }
        if (entries.isEmpty()) {
            g.drawCenteredString(font, Component.literal("You sent no bug reports in the last 30 days.").withStyle(ChatFormatting.GRAY), width / 2, top + 20, 0xAAAAAA);
            return;
        }
        int content = 0;
        for (Entry e : entries) content += rowHeight(e, w) + ROW_GAP;
        scroll = Math.max(0, Math.min(scroll, Math.max(0, content - (bottom - top))));
        g.enableScissor(x - 4, top, x + w + 4, bottom);
        int y = top - (int) scroll;
        for (Entry e : entries) {
            int h = rowHeight(e, w);
            if (y + h >= top && y <= bottom) drawRow(g, e, x, y, w, h, mouseX, mouseY);
            y += h + ROW_GAP;
        }
        g.disableScissor();
        if (total > entries.size())
            g.drawCenteredString(font, Component.literal("Showing the newest " + entries.size() + " of " + total + ".").withStyle(ChatFormatting.DARK_GRAY), width / 2, bottom + 2, 0x777777);
    }

    private int rowHeight(Entry e, int w) {
        int h = 6 + 10 + 2 + Math.min(3, font.split(Component.literal(e.text), w - 16).size()) * 10;
        if (e.fix != null) h += 2 + Math.min(3, font.split(Component.literal("Fix: " + e.fix), w - 16).size()) * 10;
        return h + 6;
    }

    private void drawRow(GuiGraphics g, Entry e, int x, int y, int w, int h, int mx, int my) {
        int accent = statusColor(e.status);
        g.fill(x, y, x + w, y + h, 0xAA101418);
        g.fill(x, y, x + 2, y + h, 0xFF000000 | accent);
        g.renderOutline(x, y, w, h, 0x40FFFFFF);
        int tx = x + 8, ty = y + 6;
        boolean overId = mx >= tx && mx <= tx + font.width(e.code) && my >= ty - 1 && my <= ty + 9;
        boolean justCopied = e.code.equals(copiedCode) && System.currentTimeMillis() - copiedAt < 1500;
        g.drawString(font, Component.literal(e.code).withStyle(st -> st.withBold(true).withUnderlined(overId).withColor(ChatFormatting.YELLOW)), tx, ty, 0xFFFF55);
        int after = tx + font.width(Component.literal(e.code).withStyle(ChatFormatting.BOLD)) + 8;
        g.drawString(font, Component.literal(justCopied ? "copied" : ago(e.timeMs)).withStyle(justCopied ? ChatFormatting.GREEN : ChatFormatting.GRAY), after, ty, 0xAAAAAA);
        String st = statusName(e.status);
        g.drawString(font, Component.literal(st).withStyle(st2 -> st2.withBold(true)), x + w - 8 - font.width(Component.literal(st).withStyle(ChatFormatting.BOLD)), ty, accent);
        ty += 12;
        List<FormattedCharSequence> lines = font.split(Component.literal(e.text), w - 16);
        for (int i = 0; i < Math.min(3, lines.size()); i++, ty += 10)
            g.drawString(font, lines.get(i), tx, ty, 0xDDDDDD);
        if (e.fix != null) {
            ty += 2;
            List<FormattedCharSequence> fl = font.split(Component.literal("Fix: ").withStyle(ChatFormatting.BOLD).append(Component.literal(e.fix).withStyle(st3 -> st3.withBold(false))), w - 16);
            for (int i = 0; i < Math.min(3, fl.size()); i++, ty += 10) g.drawString(font, fl.get(i), tx, ty, 0x55FF55);
        }
    }

    @Override
    public boolean mouseClicked(double mx, double my, int button) {
        if (button == 0 && entries != null && error == null) {
            int w = panelW(), x = (width - w) / 2, top = 34, bottom = height - 40;
            int y = top - (int) scroll;
            for (Entry e : entries) {
                int h = rowHeight(e, w), tx = x + 8, ty = y + 6;
                if (my >= top && my <= bottom && mx >= tx && mx <= tx + font.width(e.code) && my >= ty - 1 && my <= ty + 9) {
                    Minecraft.getInstance().keyboardHandler.setClipboard(e.code);
                    copiedCode = e.code;
                    copiedAt = System.currentTimeMillis();
                    return true;
                }
                y += h + ROW_GAP;
            }
        }
        return super.mouseClicked(mx, my, button);
    }

    @Override
    public boolean mouseScrolled(double mx, double my, double dx, double dy) {
        scroll = Math.max(0, scroll - dy * 20);
        return true;
    }

    @Override
    public void onClose() {
        MyReports.onAnswer = null;
        Minecraft.getInstance().setScreen(parent);
    }

    private static int statusColor(String s) {
        return switch (s) {
            case "investigating" -> 0xFFAA00;
            case "resolved" -> 0x55FF55;
            case "false_positive" -> 0x999999;
            default -> 0x55AAFF;
        };
    }

    private static String statusName(String s) {
        return switch (s) {
            case "investigating" -> "Staff are on it";
            case "resolved" -> "Resolved";
            case "false_positive" -> "Closed";
            default -> "Sent, not seen yet";
        };
    }

    private static String ago(long t) {
        long d = Math.max(0, System.currentTimeMillis() - t);
        if (d < 3_600_000L) return Math.max(1, d / 60_000) + " min ago";
        if (d < 172_800_000L) return d / 3_600_000L + " h ago";
        return d / 86_400_000L + " days ago";
    }

    private static String str(JsonObject o, String k) {
        return o.has(k) && o.get(k).isJsonPrimitive() ? o.get(k).getAsString() : "";
    }
}
