package com.fjornlabs.crashforensics.clientgui;

import com.fjornlabs.crashforensics.CrashForensics;
import com.fjornlabs.crashforensics.client.ClientCompanion;
import com.fjornlabs.crashforensics.client.ActionLog;
import com.fjornlabs.crashforensics.client.ClientConfig;
import com.fjornlabs.crashforensics.client.CrashCollector;
import com.fjornlabs.crashforensics.client.UploadClient;
import com.fjornlabs.crashforensics.incident.ClientUploads;
import com.fjornlabs.crashforensics.mc.Chat;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.Checkbox;
import net.minecraft.client.gui.components.MultiLineEditBox;
import net.minecraft.client.gui.components.Tooltip;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.CommonComponents;
import net.minecraft.network.chat.Component;
import net.neoforged.fml.loading.FMLPaths;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.util.tinyfd.TinyFileDialogs;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * "Report a problem": what happened (up to 1000 characters), whether to add the game's latest.log, and files the player
 * picks with their system's file dialog (it opens in the screenshots folder): up to 3 pictures (PNG or JPEG, 3 MB each)
 * and 3 text files such as other logs or configs (1 MB each). Sent through
 * the same upload the crash reports use; the server answers with the incident ID, which is shown here and copied. Without
 * the upload settings, the text goes as the server command /bugreport instead (text only). Client only.
 */
public final class BugReportScreen extends Screen {
    private static final int MAX_LOG_CHARS = 1_400_000;
    private final String prefill;
    private static final int MAX_IMAGES = 3, MAX_IMAGE_BYTES = 3 * 1024 * 1024;
    private static final int MAX_TEXT_FILES = 3, MAX_TEXT_BYTES = 1024 * 1024, MAX_TOTAL_CHARS = 3_600_000;
    private static final List<String> TEXT_EXT = List.of(".log", ".txt", ".json", ".json5", ".toml", ".cfg", ".conf", ".properties", ".yml", ".yaml", ".csv", ".ini", ".md");
    private final List<Path> images = new ArrayList<>(), texts = new ArrayList<>();
    private MultiLineEditBox box;
    private Checkbox logBox;
    private Button pick, clearPics;
    private Button send;
    private Component status = Component.empty();
    private boolean sending, done;

    BugReportScreen(String prefill) {
        super(Component.literal("Report a problem"));
        this.prefill = prefill == null ? "" : prefill;
    }

    @Override
    protected void init() {
        int w = Math.min(380, width - 40), x = (width - w) / 2, y = Math.max(10, height / 2 - 120);
        String keep = box == null ? prefill : box.getValue();
        box = new MultiLineEditBox(font, x, y + 36, w, 96,
                Component.literal("What happened? What were you doing just before? Where?"), Component.literal("Description"));
        box.setCharacterLimit(1000);
        box.setValue(keep);
        addRenderableWidget(box);
        boolean online = ClientCompanion.uploadConfig() != null;
        logBox = addRenderableWidget(Checkbox.builder(Component.literal("Add my latest.log (personal details removed)"), font).pos(x, y + 142).selected(online).build());
        logBox.active = online;
        pick = addRenderableWidget(Button.builder(Component.literal("Add files..."), b -> pickFiles()).bounds(x, y + 162, 120, 20)
                .tooltip(Tooltip.create(Component.literal("Pictures (PNG, JPEG, 3 MB) and text files such as logs or configs (1 MB), 3 of each"))).build());
        clearPics = addRenderableWidget(Button.builder(Component.literal("Remove files"), b -> {
            images.clear();
            texts.clear();
            status = Component.empty();
            updatePicButtons();
        }).bounds(x + 126, y + 162, 110, 20).build());
        updatePicButtons();
        addRenderableWidget(Button.builder(CommonComponents.GUI_CANCEL, b -> onClose()).bounds(x, y + 218, 100, 20).build());
        Button mine = addRenderableWidget(Button.builder(Component.literal("My reports"), b -> minecraft.setScreen(new MyReportsScreen(this))).bounds(x + 106, y + 218, 100, 20)
                .tooltip(Tooltip.create(Component.literal(MyReportsScreen.available() ? "Your bug reports and what staff did with them" : "This server does not support it"))).build());
        mine.active = MyReportsScreen.available();
        send = addRenderableWidget(Button.builder(Component.literal(done ? "Close" : "Send report"), b -> {
            if (done) onClose();
            else send();
        }).bounds(x + w - 140, y + 218, 140, 20).build());
        send.active = !sending;
        setInitialFocus(box);
    }

    @Override
    public void render(GuiGraphics g, int mouseX, int mouseY, float partial) {
        super.render(g, mouseX, mouseY, partial);
        int w = Math.min(380, width - 40), x = (width - w) / 2, y = Math.max(10, height / 2 - 120);
        g.drawCenteredString(font, title, width / 2, y + 4, 0xFFFFFF);
        g.drawString(font, Component.literal("Something wrong that is not a crash? Tell the staff.").withStyle(ChatFormatting.GRAY), x, y + 20, 0xAAAAAA);
        boolean online = ClientCompanion.uploadConfig() != null;
        String pics = images.isEmpty() && texts.isEmpty() ? "No files (optional; F2 in game makes screenshots)" : counts() + ": " + names();
        if (online)
            g.drawString(font, Component.literal(font.plainSubstrByWidth(pics, w - 244)).withStyle(ChatFormatting.GRAY), x + 242, y + 168, 0xAAAAAA);
        g.drawString(font, Component.literal(online ? "Your mod list and system info are linked automatically." : "Only the text can be sent (the mod's upload is not set up).").withStyle(ChatFormatting.DARK_GRAY), x, y + 190, 0x888888);
        g.drawString(font, status, x, y + 204, 0xFFFFFF);
    }

    private void send() {
        String text = box.getValue().replace('\n', ' ').strip();
        if (text.length() < 5) {
            status = Component.literal("Please describe the problem in a few words.").withStyle(ChatFormatting.RED);
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            onClose();
            return;
        }
        ClientConfig cfg = ClientCompanion.uploadConfig();
        if (cfg == null) {
            // no upload settings: the server command (text only); the server answers in chat with the incident ID
            mc.player.connection.sendCommand("bugreport " + (text.length() > 240 ? text.substring(0, 240) : text));
            onClose();
            return;
        }
        boolean withLog = logBox.selected();
        List<Path> pics = List.copyOf(images), extraPaths = List.copyOf(texts);
        String name = mc.getUser().getName(), uuid = mc.getUser().getProfileId().toString();
        sending = true;
        send.active = false;
        status = Component.literal("Sending...").withStyle(ChatFormatting.GRAY);
        Thread t = new Thread(() -> {
            List<UploadClient.ReportFile> extra = new ArrayList<>();
            int extraChars = 0;
            for (Path p : extraPaths) {
                String s = readText(p);
                if (s == null) continue;
                String n = p.getFileName().toString();
                extra.add(new UploadClient.ReportFile(n, n.toLowerCase(Locale.ROOT).endsWith(".log") ? "log" : "other", ClientUploads.redact(s)));
                extraChars += s.length();
            }
            CrashCollector.File actions = ActionLog.current();
            if (actions != null) {
                extra.add(new UploadClient.ReportFile(actions.name(), actions.kind(), actions.text()));
                extraChars += actions.text().length();
            }
            String log = withLog ? latestLog(Math.min(MAX_LOG_CHARS, MAX_TOTAL_CHARS - extraChars)) : null;
            List<byte[]> data = new ArrayList<>();
            for (Path p : pics) {
                try {
                    data.add(Files.readAllBytes(p));
                } catch (IOException ignored) {
                }
            }
            UploadClient.Result r = UploadClient.uploadReport(cfg, name, uuid, text, log, data, extra);
            mc.execute(() -> done(r));
        }, "CrashForensics-BugReport");
        t.setDaemon(true);
        t.start();
    }

    private void done(UploadClient.Result r) {
        sending = false;
        Minecraft mc = Minecraft.getInstance();
        if (r.ok() && !r.code().isEmpty()) {
            done = true;
            String code = r.code();
            mc.keyboardHandler.setClipboard(code);
            boolean filesLost = r.message().contains("files could not be added");
            status = Component.literal("Sent! Your report's ID is " + code + " (copied)." + (filesLost ? " Its files could not be added." : ""))
                    .withStyle(filesLost ? ChatFormatting.GOLD : ChatFormatting.GREEN);
            if (mc.player != null) mc.player.displayClientMessage(Chat.line(Chat.Tone.OK,
                    "Your bug report was sent. Its ID is " + code + ". You will get a message when staff look at it."), false);
        } else {
            status = Component.literal("Not sent: " + r.message()).withStyle(ChatFormatting.RED);
            CrashForensics.LOGGER.warn("[CrashForensics] bug report not sent: {}", r.message());
        }
        if (send != null) {
            send.setMessage(Component.literal(done ? "Close" : "Send report"));
            send.active = true;
        }
        updatePicButtons();
    }

    private void updatePicButtons() {
        boolean online = ClientCompanion.uploadConfig() != null;
        if (pick != null) pick.active = online && !sending && !done && (images.size() < MAX_IMAGES || texts.size() < MAX_TEXT_FILES);
        if (clearPics != null) clearPics.active = online && !sending && !done && !(images.isEmpty() && texts.isEmpty());
    }

    private String counts() {
        List<String> parts = new ArrayList<>();
        if (!images.isEmpty()) parts.add(images.size() + " picture" + (images.size() == 1 ? "" : "s"));
        if (!texts.isEmpty()) parts.add(texts.size() + " file" + (texts.size() == 1 ? "" : "s"));
        return String.join(", ", parts);
    }

    private String names() {
        StringBuilder b = new StringBuilder();
        List<Path> all = new ArrayList<>(images);
        all.addAll(texts);
        for (Path p : all) {
            if (b.length() > 0) b.append(", ");
            b.append(p.getFileName());
        }
        return b.toString();
    }

    /**
     * The system's own file dialog (it may take a moment to appear), on its own thread so the game keeps drawing. Pictures
     * (PNG, JPEG, 3 MB) and text files (1 MB), 3 of each; the reason for anything left out is shown.
     */
    private void pickFiles() {
        Minecraft mc = Minecraft.getInstance();
        Path start = FMLPaths.GAMEDIR.get().resolve("screenshots");
        String startDir = (Files.isDirectory(start) ? start : FMLPaths.GAMEDIR.get()).toAbsolutePath() + File.separator;
        pick.active = false;
        Thread t = new Thread(() -> {
            String chosen = null;
            try (MemoryStack stack = MemoryStack.stackPush()) {
                org.lwjgl.PointerBuffer filters = stack.mallocPointer(3 + TEXT_EXT.size());
                for (String e : List.of(".png", ".jpg", ".jpeg")) filters.put(stack.UTF8("*" + e));
                for (String e : TEXT_EXT) filters.put(stack.UTF8("*" + e));
                filters.flip();
                chosen = TinyFileDialogs.tinyfd_openFileDialog("Files for your bug report", startDir, filters, "Pictures and text files", true);
            } catch (RuntimeException | LinkageError e) {
                CrashForensics.LOGGER.warn("[CrashForensics] the file dialog could not be opened: {}", e.toString());
            }
            String result = chosen;
            mc.execute(() -> addPicked(result));
        }, "CrashForensics-PickPictures");
        t.setDaemon(true);
        t.start();
    }

    private void addPicked(String chosen) {
        List<String> problems = new ArrayList<>();
        if (chosen != null) for (String s : chosen.split("\\|")) {
            if (s.isBlank()) continue;
            Path p = Path.of(s);
            String n = p.getFileName().toString().toLowerCase(Locale.ROOT);
            try {
                if (!Files.isRegularFile(p)) {
                    problems.add(p.getFileName() + " is not a file");
                    continue;
                }
                if (n.endsWith(".png") || n.endsWith(".jpg") || n.endsWith(".jpeg")) {
                    if (images.contains(p)) continue;
                    if (images.size() >= MAX_IMAGES) problems.add(p.getFileName() + ": only " + MAX_IMAGES + " pictures");
                    else if (Files.size(p) > MAX_IMAGE_BYTES) problems.add(p.getFileName() + " is larger than 3 MB");
                    else images.add(p);
                } else if (TEXT_EXT.stream().anyMatch(n::endsWith)) {
                    if (texts.contains(p)) continue;
                    if (texts.size() >= MAX_TEXT_FILES) problems.add(p.getFileName() + ": only " + MAX_TEXT_FILES + " text files");
                    else if (Files.size(p) > MAX_TEXT_BYTES) problems.add(p.getFileName() + " is larger than 1 MB");
                    else if (readText(p) == null) problems.add(p.getFileName() + " is not a text file");
                    else texts.add(p);
                } else problems.add(p.getFileName() + " is not a picture or text file");
            } catch (IOException | RuntimeException e) {
                problems.add(p.getFileName() + " could not be read");
            }
        }
        status = problems.isEmpty() ? Component.empty() : Component.literal("Left out: " + String.join("; ", problems)).withStyle(ChatFormatting.GOLD);
        updatePicButtons();
    }

    /**
     * The end of logs/latest.log, with IP addresses, home-folder names and tokens removed.
     */
    private static String latestLog(int maxChars) {
        try {
            Path f = FMLPaths.GAMEDIR.get().resolve("logs").resolve("latest.log");
            if (!Files.isRegularFile(f)) return null;
            String s = Files.readString(f, StandardCharsets.UTF_8);
            if (maxChars <= 0) return null;
            if (s.length() > maxChars) s = s.substring(s.length() - maxChars);
            return ClientUploads.redact(s);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** A small text file's content, or null when it is too large, unreadable or binary (has NUL bytes). */
    private static String readText(Path p) {
        try {
            if (Files.size(p) > MAX_TEXT_BYTES) return null;
            byte[] d = Files.readAllBytes(p);
            for (byte x : d) if (x == 0) return null;
            return new String(d, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    @Override
    public boolean isPauseScreen() {
        return false;
    }
}
