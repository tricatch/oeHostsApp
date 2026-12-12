package tricatch.oehostsapp.ui;

import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;

/**
 * {@code .oe-toast}: a white box with a green border at the top center, just below the navbar so it
 * never covers the navbar's buttons; gone after 2.5 s; at least {@link #MIN_WIDTH} wide.
 */
final class Toast {

    private static final int MIN_WIDTH = 280;

    private static JComponent current;

    private Toast() {}

    static void show(JFrame frame, String text) {
        JLayeredPane layers = frame.getLayeredPane();
        if (current != null) layers.remove(current);
        JLabel l = new JLabel(Ui.plain(text), Ui.icon("circle-dashed-check", 16, Ui.BC500), SwingConstants.LEFT) {
            @Override
            protected void paintComponent(Graphics g) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setColor(new Color(0, 0, 0, 18));
                int arc = Ui.px(24), sh = Ui.px(3);
                g2.fillRoundRect(1, sh, getWidth() - 2, getHeight() - sh, arc, arc);
                g2.setColor(Color.WHITE);
                g2.fillRoundRect(0, 0, getWidth() - 1, getHeight() - sh, arc, arc);
                g2.setColor(Ui.BC300);
                g2.drawRoundRect(0, 0, getWidth() - 1, getHeight() - sh - 1, arc, arc);
                g2.dispose();
                super.paintComponent(g);
            }
        };
        l.setIconTextGap(Ui.px(10));
        l.setFont(Ui.font(Font.BOLD, 13f));
        l.setForeground(new Color(0x3a6b1a));
        l.setBorder(Ui.pad(12, 22, 15, 22));
        l.setHorizontalAlignment(SwingConstants.CENTER);
        // Measured once in the window: before that the label has no graphics configuration, its
        // font metrics come out narrower than what is painted (HiDPI, Korean fallback font) and
        // a long message ends in "...". A few pixels spare cover rounding.
        layers.add(l, JLayeredPane.POPUP_LAYER);
        Dimension d = l.getPreferredSize();
        // Short messages ("Exported.") would make a stubby box: keep a minimum width.
        d.width = Math.max(d.width + Ui.px(6), Ui.px(MIN_WIDTH));
        l.setBounds((layers.getWidth() - d.width) / 2, belowNavbar(frame) + Ui.px(16), d.width, d.height);
        layers.repaint();
        current = l;
        Timer t = new Timer(2500, e -> {
            layers.remove(l);
            layers.repaint();
            if (current == l) current = null;
        });
        t.setRepeats(false);
        t.start();
    }

    /** The bottom of the window's navbar (the content pane's north part), or 0 without one. */
    private static int belowNavbar(JFrame frame) {
        if (!(frame.getContentPane() instanceof JComponent root) || !(root.getLayout() instanceof BorderLayout b)) return 0;
        Component north = b.getLayoutComponent(BorderLayout.NORTH);
        return north == null ? 0 : SwingUtilities.convertPoint(root, 0, north.getY() + north.getHeight(), frame.getLayeredPane()).y;
    }
}
