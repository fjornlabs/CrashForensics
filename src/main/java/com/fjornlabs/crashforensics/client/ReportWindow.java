package com.fjornlabs.crashforensics.client;

import javax.swing.*;
import java.awt.*;
import java.awt.geom.Path2D;
import java.awt.geom.RoundRectangle2D;
import java.awt.image.BufferedImage;

/**
 * The window shown by the helper process after it sent a crash report: the incident ID with a Copy button, so the
 * player can give it to staff. Plain and flat in the panel's dark colours (Java's own look: the system look on Linux
 * ignores colours). Plain Swing, no Minecraft classes.
 */
public final class ReportWindow implements ReportPrompt {
    static final Color BG = new Color(0x161B22), FIELD = new Color(0x0D1117), INK = new Color(0xE6EDF3),
            MUTED = new Color(0x8B949E), LINE = new Color(0x30363D), BUTTON = new Color(0x21262D),
            BUTTON_HOVER = new Color(0x2B3139), ACCENT = new Color(0x2F81F7), ACCENT_HOVER = new Color(0x4C93F8),
            OK = new Color(0x3FB950);

    private static final int PAD = 20;

    /**
     * Java's own look on every system: the system look (GTK on Linux) ignores the window's colours. Smooth fonts on.
     * Must run before the first Swing component is made.
     */
    static void lookAndFeel() {
        System.setProperty("awt.useSystemAAFontSettings", "on");
        System.setProperty("swing.aatext", "true");
        try {
            UIManager.setLookAndFeel(UIManager.getCrossPlatformLookAndFeelClassName());
        } catch (Exception | LinkageError ignored) {
        }
        UIManager.put("Panel.background", BG);
        UIManager.put("TextField.selectionBackground", ACCENT);
        UIManager.put("TextField.selectionForeground", Color.WHITE);
    }

    /**
     * Copied text on Linux only stays available while the program that copied it runs; this helper ends when the window
     * closes. So after a copy, wait (no window) until something else is copied or 10 minutes passed.
     */
    private static final java.util.concurrent.CountDownLatch clipboardFree = new java.util.concurrent.CountDownLatch(1);
    private static volatile boolean copied;

    static void copy(String text) {
        java.awt.datatransfer.StringSelection s = new java.awt.datatransfer.StringSelection(text);
        java.awt.Toolkit.getDefaultToolkit().getSystemClipboard().setContents(s, (clip, contents) -> clipboardFree.countDown());
        copied = true;
    }

    @Override
    public void sent(String code, String destination) {
        try {
            SwingUtilities.invokeAndWait(() -> {
                lookAndFeel();
                JDialog d = new JDialog((Frame) null, "Crash report sent", true);
                d.setDefaultCloseOperation(WindowConstants.DISPOSE_ON_CLOSE);
                d.setAlwaysOnTop(true);
                d.setIconImage(icon(64));
                JButton ok = button("OK", true);
                ok.addActionListener(e -> d.dispose());
                d.setContentPane(buildSent(code, destination, ok));
                d.getRootPane().setDefaultButton(ok);
                d.pack();
                d.setResizable(false);
                d.setLocationRelativeTo(null);
                d.setVisible(true);
            });
        } catch (Exception | LinkageError ignored) {
        }
        if (copied) try {
            clipboardFree.await(10, java.util.concurrent.TimeUnit.MINUTES);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /**
     * Title, one line on where it went, the ID with Copy, what to do with it, OK.
     */
    static JPanel buildSent(String code, String destination, JButton ok) {
        JPanel root = new JPanel();
        root.setLayout(new BoxLayout(root, BoxLayout.Y_AXIS));
        root.setBackground(BG);
        root.setBorder(BorderFactory.createEmptyBorder(PAD, PAD, PAD, PAD));

        root.add(label("Your crash report was sent", 17, Font.BOLD, INK));
        root.add(Box.createVerticalStrut(4));
        root.add(label("The staff of " + clip(destination, 40) + " received it.", 13, Font.PLAIN, MUTED));
        root.add(Box.createVerticalStrut(16));
        root.add(label("Incident ID", 12, Font.PLAIN, MUTED));
        root.add(Box.createVerticalStrut(4));

        JPanel row = new JPanel(new BorderLayout(8, 0));
        row.setOpaque(false);
        row.setAlignmentX(Component.LEFT_ALIGNMENT);
        JTextField id = new JTextField(code);
        id.setEditable(false);
        id.setFont(new Font(Font.MONOSPACED, Font.BOLD, 20));
        id.setForeground(INK);
        id.setBackground(FIELD);
        id.setCaretColor(FIELD);
        id.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(LINE), BorderFactory.createEmptyBorder(6, 10, 6, 10)));
        row.add(id, BorderLayout.CENTER);
        JButton copy = button("Copy", false);
        copy.addActionListener(e -> {
            try {
                copy(code);
                copy.setText("Copied");
                copy.setForeground(OK);
            } catch (RuntimeException | LinkageError ex) {
                copy.setText("Select it");
            }
        });
        row.add(copy, BorderLayout.EAST);
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, row.getPreferredSize().height));
        root.add(row);

        root.add(Box.createVerticalStrut(14));
        root.add(label("Give this ID to the staff, for example in a Discord ticket.", 13, Font.PLAIN, INK));
        root.add(Box.createVerticalStrut(4));
        root.add(label("Lost it? In game, /lastcrash shows it again.", 13, Font.PLAIN, MUTED));
        root.add(Box.createVerticalStrut(18));

        JPanel foot = new JPanel(new FlowLayout(FlowLayout.RIGHT, 0, 0));
        foot.setOpaque(false);
        foot.setAlignmentX(Component.LEFT_ALIGNMENT);
        foot.add(ok);
        foot.setMaximumSize(new Dimension(Integer.MAX_VALUE, foot.getPreferredSize().height));
        root.add(foot);
        root.setPreferredSize(new Dimension(420, root.getPreferredSize().height));
        return root;
    }

    /**
     * The window's icon: a magnifier over a crack on a dark square.
     */
    // The CrashForensics logo (assets/logo.svg): a heartbeat line with a red glitch, on dark blue.
    static Image icon(int size) {
        BufferedImage img = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = (Graphics2D) img.getGraphics();
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
        float s = size / 128f;
        g.setColor(new Color(0x12233d));
        g.fill(new RoundRectangle2D.Float(0, 0, size, size, 48 * s, 48 * s));
        g.setStroke(new BasicStroke(7 * s, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
        g.setColor(new Color(0x4cc9f0));
        g.draw(line(s, 14, 68, 36, 68, 44, 52, 52, 84, 58, 64));
        g.draw(line(s, 71, 60, 78, 36, 88, 96, 94, 68, 114, 68));
        g.setColor(new Color(0xff5a5f));
        g.draw(line(s, 58, 64, 63, 54, 66, 74, 71, 60));
        g.dispose();
        return img;
    }

    private static Path2D line(float s, float... xy) {
        Path2D p = new Path2D.Float();
        p.moveTo(xy[0] * s, xy[1] * s);
        for (int i = 2; i < xy.length; i += 2) p.lineTo(xy[i] * s, xy[i + 1] * s);
        return p;
    }

    private static JLabel label(String s, float size, int style, Color c) {
        JLabel l = new JLabel(s);
        l.setFont(l.getFont().deriveFont(style, size));
        l.setForeground(c);
        l.setAlignmentX(Component.LEFT_ALIGNMENT);
        return l;
    }

    private static String clip(String s, int max) {
        if (s == null || s.isBlank()) return "the server";
        return s.length() <= max ? s : s.substring(0, max - 1) + "…";
    }

    /** A flat button with a 1 px border; the primary one is filled with the accent colour. */
    private static JButton button(String s, boolean primary) {
        JButton b = new JButton(s) {
            @Override
            protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                boolean over = getModel().isRollover();
                RoundRectangle2D r = new RoundRectangle2D.Float(0.5f, 0.5f, getWidth() - 1, getHeight() - 1, 6, 6);
                g2.setColor(primary ? (over ? ACCENT_HOVER : ACCENT) : (over ? BUTTON_HOVER : BUTTON));
                g2.fill(r);
                if (!primary) {
                    g2.setColor(LINE);
                    g2.draw(r);
                }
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
        b.setFont(b.getFont().deriveFont(Font.PLAIN, 13f));
        b.setBorder(BorderFactory.createEmptyBorder(7, 16, 7, 16));
        return b;
    }
}
