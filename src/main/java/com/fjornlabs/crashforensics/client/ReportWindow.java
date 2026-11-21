package com.fjornlabs.crashforensics.client;

import javax.swing.*;
import java.awt.*;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.RoundRectangle2D;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The window shown by the helper process after the game stopped unexpectedly: what happened, which files would be sent,
 * a preview of each, and an explicit Send / Don't send choice. Plain Swing, no Minecraft classes.
 */
public final class ReportWindow implements ReportPrompt {
    static final Color BG = new Color(0xF3F0EA), CARD = Color.WHITE, INK = new Color(0x1E2A32), MUTED = new Color(0x667380),
            ACCENT = new Color(0x0E7C6B), ACCENT_DARK = new Color(0x0A5F52), LINE = new Color(0xDDD8CE);

    static final int WIDTH = 520;

    @Override
    public Decision ask(Request r) {
        Decision[] out = {null};
        try {
            SwingUtilities.invokeAndWait(() -> out[0] = show(r));
        } catch (Exception | LinkageError e) {
            return null;
        }
        return out[0];
    }

    private static Decision show(Request r) {
        try { UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName()); } catch (Exception | LinkageError ignored) { }
        Decision[] res = {new Decision(false, Set.of(), false)};   // closing the window = don't send
        JDialog d = new JDialog((Frame) null, "Crash Forensics", true);
        d.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
        d.setAlwaysOnTop(true);
        d.setContentPane(build(r, dec -> { res[0] = dec; d.dispose(); }));
        d.pack();
        d.setLocationRelativeTo(null);
        d.setVisible(true);
        return res[0];
    }

    /** The window content; separate from the dialog so it can be tested and painted without a screen. */
    static JPanel build(Request r, Consumer<Decision> done) {
        JPanel root = new JPanel(new BorderLayout(0, 14));
        root.setBackground(BG);
        root.setBorder(BorderFactory.createEmptyBorder(22, 26, 20, 26));

        JPanel head = column();
        JLabel brand = label("CRASH FORENSICS", 11, Font.BOLD, ACCENT);
        head.add(brand);
        head.add(Box.createVerticalStrut(6));
        head.add(label("The game stopped unexpectedly", 21, Font.BOLD, INK));
        head.add(Box.createVerticalStrut(8));
        head.add(text("You can send a report to the staff of " + r.destination() + " so they can find out why. Nothing leaves your computer until you press Send.", 13, MUTED));
        head.add(Box.createVerticalStrut(10));
        String facts = r.player() + (r.sessionSeconds() > 0 ? "  ·  played " + duration(r.sessionSeconds()) : "") + (r.server().isEmpty() ? "" : "  ·  server " + r.server());
        head.add(label(facts, 12, Font.PLAIN, INK));
        root.add(head, BorderLayout.NORTH);

        // files
        JPanel list = new JPanel();
        list.setLayout(new BoxLayout(list, BoxLayout.Y_AXIS));
        list.setBackground(CARD);
        JCheckBox[] boxes = new JCheckBox[r.files().size()];
        JButton[] sendRef = new JButton[1];
        Runnable refresh = () -> {
            boolean any = false;
            for (JCheckBox b : boxes) any |= b.isSelected();
            if (sendRef[0] != null) sendRef[0].setEnabled(any);
        };
        for (int i = 0; i < boxes.length; i++) {
            CrashCollector.File f = r.files().get(i);
            JPanel row = new JPanel(new BorderLayout(10, 0));
            row.setBackground(CARD);
            row.setBorder(BorderFactory.createEmptyBorder(9, 12, 9, 12));
            row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 44));
            JCheckBox cb = new JCheckBox(f.name(), true);
            cb.setOpaque(false);
            cb.setForeground(INK);
            cb.setFont(cb.getFont().deriveFont(Font.PLAIN, 13f));
            cb.setFocusPainted(false);
            cb.addActionListener(e -> refresh.run());
            boxes[i] = cb;
            row.add(cb, BorderLayout.CENTER);
            JPanel right = new JPanel(new GridBagLayout());
            right.setOpaque(false);
            GridBagConstraints gc = new GridBagConstraints();
            gc.insets = new Insets(0, 14, 0, 0);
            right.add(label(size(f.text().length()), 12, Font.PLAIN, MUTED), gc);
            right.add(link("Preview", () -> preview(root, f)), gc);
            row.add(right, BorderLayout.EAST);
            list.add(row);
            if (i < boxes.length - 1) {
                JSeparator sep = new JSeparator();
                sep.setForeground(LINE);
                sep.setMaximumSize(new Dimension(Integer.MAX_VALUE, 1));
                list.add(sep);
            }
        }
        JScrollPane sp = new JScrollPane(list);
        sp.setBorder(BorderFactory.createLineBorder(LINE));
        sp.getViewport().setBackground(CARD);
        sp.setAlignmentX(Component.LEFT_ALIGNMENT);
        sp.setPreferredSize(new Dimension(WIDTH, Math.min(230, 12 + boxes.length * 47)));

        JPanel mid = column();
        mid.add(label("What would be sent", 12, Font.BOLD, INK));
        mid.add(Box.createVerticalStrut(6));
        mid.add(sp);
        mid.add(Box.createVerticalStrut(8));
        mid.add(text("IP addresses, user names inside file paths and access tokens were already removed. Untick anything you do not want to share, or use Preview to read a file first.", 12, MUTED));
        root.add(mid, BorderLayout.CENTER);

        // footer
        JPanel foot = column();
        JCheckBox always = new JCheckBox("Send future reports automatically, without asking");
        always.setOpaque(false);
        always.setForeground(MUTED);
        always.setFont(always.getFont().deriveFont(Font.PLAIN, 12f));
        always.setFocusPainted(false);
        always.setAlignmentX(Component.LEFT_ALIGNMENT);
        foot.add(always);
        foot.add(Box.createVerticalStrut(12));
        JPanel buttons = new JPanel(new FlowLayout(FlowLayout.RIGHT, 10, 0));
        buttons.setOpaque(false);
        buttons.setAlignmentX(Component.LEFT_ALIGNMENT);
        JButton no = pill("Don't send", false);
        JButton yes = pill("Send report", true);
        sendRef[0] = yes;
        no.addActionListener(e -> done.accept(new Decision(false, Set.of(), false)));
        yes.addActionListener(e -> {
            Set<String> chosen = new LinkedHashSet<>();
            for (int i = 0; i < boxes.length; i++) if (boxes[i].isSelected()) chosen.add(r.files().get(i).name());
            done.accept(new Decision(true, chosen, always.isSelected()));
        });
        buttons.add(no);
        buttons.add(yes);
        foot.add(buttons);
        root.add(foot, BorderLayout.SOUTH);
        root.setPreferredSize(new Dimension(572, root.getPreferredSize().height));
        refresh.run();
        return root;
    }

    private static void preview(Component parent, CrashCollector.File f) {
        JTextArea ta = new JTextArea(f.text().length() > 200_000 ? f.text().substring(f.text().length() - 200_000) : f.text());
        ta.setEditable(false);
        ta.setFont(new Font(Font.MONOSPACED, Font.PLAIN, 12));
        ta.setCaretPosition(ta.getDocument().getLength());
        JScrollPane s = new JScrollPane(ta);
        s.setPreferredSize(new Dimension(760, 460));
        JDialog d = new JDialog(SwingUtilities.getWindowAncestor(parent), f.name() + " (what will be sent)", Dialog.ModalityType.APPLICATION_MODAL);
        d.setContentPane(s);
        d.pack();
        d.setLocationRelativeTo(parent);
        d.setVisible(true);
    }

    // --- small look helpers
    private static JPanel column() {
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setOpaque(false);
        return p;
    }

    private static JLabel label(String s, int size, int style, Color c) {
        JLabel l = new JLabel(s);
        l.setFont(l.getFont().deriveFont(style, (float) size));
        l.setForeground(c);
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        return l;
    }

    /** Wrapped paragraph, wrapped by hand with the font's own metrics (Swing's HTML wrapping proved unreliable inside BoxLayout). */
    private static JComponent text(String s, int size, Color c) {
        JPanel p = new JPanel();
        p.setLayout(new BoxLayout(p, BoxLayout.Y_AXIS));
        p.setOpaque(false);
        p.setAlignmentX(Component.LEFT_ALIGNMENT);
        Font f = new JLabel().getFont().deriveFont(Font.PLAIN, (float) size);
        FontMetrics fm = new JLabel().getFontMetrics(f);
        StringBuilder line = new StringBuilder();
        for (String w : s.split(" ")) {
            if (line.length() > 0 && fm.stringWidth(line + " " + w) > WIDTH - 12) { p.add(label(line.toString(), size, Font.PLAIN, c)); line.setLength(0); }
            if (line.length() > 0) line.append(' ');
            line.append(w);
        }
        if (line.length() > 0) p.add(label(line.toString(), size, Font.PLAIN, c));
        return p;
    }

    private static JLabel link(String s, Runnable action) {
        JLabel l = new JLabel(s);
        l.setFont(l.getFont().deriveFont(Font.PLAIN, 12f));
        l.setForeground(ACCENT);
        l.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        l.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent e) { action.run(); }
        });
        return l;
    }

    private static JButton pill(String s, boolean primary) {
        JButton b = new JButton(s) {
            @Override protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                Color fill = !isEnabled() ? new Color(0xC9D3D0) : primary ? (getModel().isRollover() ? ACCENT_DARK : ACCENT) : (getModel().isRollover() ? new Color(0xE9E4DA) : BG);
                g2.setColor(fill);
                g2.fill(new RoundRectangle2D.Float(0, 0, getWidth() - 1, getHeight() - 1, 18, 18));
                if (!primary) { g2.setColor(LINE); g2.draw(new RoundRectangle2D.Float(0, 0, getWidth() - 1, getHeight() - 1, 18, 18)); }
                g2.dispose();
                super.paintComponent(g);
            }
        };
        b.setContentAreaFilled(false);
        b.setBorderPainted(false);
        b.setFocusPainted(false);
        b.setOpaque(false);
        b.setRolloverEnabled(true);
        b.setForeground(primary ? Color.WHITE : INK);
        b.setFont(b.getFont().deriveFont(Font.BOLD, 13f));
        b.setBorder(BorderFactory.createEmptyBorder(8, 20, 8, 20));
        return b;
    }

    private static String size(int chars) { return chars < 1000 ? chars + " B" : chars < 1_000_000 ? (chars / 1000) + " KB" : String.format("%.1f MB", chars / 1_000_000.0); }

    private static String duration(long s) { return s < 90 ? s + " seconds" : s < 5400 ? (s / 60) + " minutes" : String.format("%.1f hours", s / 3600.0); }
}
