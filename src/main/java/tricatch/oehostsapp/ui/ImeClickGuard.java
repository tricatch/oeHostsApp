package tricatch.oehostsapp.ui;

import javax.swing.BorderFactory;
import javax.swing.JFrame;
import javax.swing.JLabel;
import javax.swing.JLayeredPane;
import javax.swing.SwingConstants;
import java.awt.AWTEvent;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.Toolkit;
import java.awt.event.AWTEventListener;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.MouseEvent;
import java.util.Locale;
import java.util.function.Supplier;

/**
 * macOS + OpenJDK: while a CJK input method (e.g. Korean) holds an unfinished composition, the JDK's
 * native view hands mouseDown to the input method first and drops it when the input method says it
 * handled it, while mouseUp always comes through. The app then gets MOUSE_RELEASED without
 * MOUSE_PRESSED and no click works (scrolling still does) until the user switches the input source.
 * The app cannot fix that (ending the composition, disabling input methods on components, switching
 * the input method from code and synthesizing the missing press were all tried and failed), so this
 * only detects the pattern and shows a banner asking for an English input source.
 *
 * <p>The banner sits large in the middle of the window on the layered pane's popup layer (it never
 * pushes the layout) and has no mouse listener and no tooltip, so it never takes mouse events from
 * what is under it. Keep it that way, and never turn it into a dialog with a button: that button could
 * not be clicked either. It hides at the next normal press. JetBrains Runtime always delivers
 * mouseDown, so it is not installed there.
 */
final class ImeClickGuard implements AWTEventListener {

    /** Orphan releases in a row before the banner shows; one happens legitimately (pressed outside the window). */
    private static final int THRESHOLD = 2;

    private final JLayeredPane pane;
    private final Supplier<String> message;
    /** Package-private for the test. */
    final JLabel banner = new JLabel("", SwingConstants.CENTER);
    private final boolean[] pressed = new boolean[8];
    private int orphanReleases;

    /**
     * Watches the mouse for {@code frame} on macOS (not on JetBrains Runtime). {@code message} gives the
     * text (lines split by a line feed); it is read each time the banner shows, so it follows a language
     * change. Call once, on the event thread; the frame lives as long as the app (a rebuild keeps it),
     * so the listener is never removed.
     */
    static void install(JFrame frame, Supplier<String> message) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String vendor = System.getProperty("java.vendor", "");
        if (!os.contains("mac") || vendor.contains("JetBrains")) return;
        Toolkit.getDefaultToolkit().addAWTEventListener(new ImeClickGuard(frame.getLayeredPane(), message), AWTEvent.MOUSE_EVENT_MASK);
    }

    /** Puts the (hidden) banner on {@code pane}, the frame's layered pane. */
    ImeClickGuard(JLayeredPane pane, Supplier<String> message) {
        this.pane = pane;
        this.message = message;
        banner.setOpaque(true);
        banner.setBackground(Ui.WARN_BG);
        banner.setForeground(Ui.WARN_TEXT);
        banner.setVisible(false);
        pane.add(banner, JLayeredPane.POPUP_LAYER);
        pane.addComponentListener(replace);
    }

    /** Window resized: center a shown banner again. */
    private final ComponentAdapter replace = new ComponentAdapter() {
        @Override
        public void componentResized(ComponentEvent e) {
            if (banner.isVisible()) place();
        }
    };

    @Override
    public void eventDispatched(AWTEvent event) {
        if (!(event instanceof MouseEvent e)) return;
        int button = e.getButton();
        if (button <= 0 || button >= pressed.length) return;
        if (e.getID() == MouseEvent.MOUSE_PRESSED) {
            pressed[button] = true;
            orphanReleases = 0;
            show(false);
        } else if (e.getID() == MouseEvent.MOUSE_RELEASED) {
            boolean hadPress = pressed[button];
            pressed[button] = false;
            if (!hadPress && ++orphanReleases >= THRESHOLD) show(true);
        }
    }

    private void show(boolean visible) {
        if (banner.isVisible() == visible) return;
        if (visible) {
            // Our own message, escaped: markup only for the line breaks and centering.
            StringBuilder html = new StringBuilder("<html><div style='text-align:center'>");
            String[] lines = message.get().split("\n");
            for (int i = 0; i < lines.length; i++) html.append(i > 0 ? "<br>" : "").append(Ui.esc(lines[i]));
            banner.setText(html.append("</div></html>").toString());
            // Font and padding now, so they follow the zoom in force.
            banner.setFont(Ui.font(Font.BOLD, 20f));
            banner.setBorder(BorderFactory.createCompoundBorder(
                    BorderFactory.createLineBorder(Ui.WARN_BORDER, Ui.px(2)), Ui.pad(24, 40, 24, 40)));
            place();
        }
        banner.setVisible(visible);
    }

    /** In the middle of the window, at most the window's width less a margin. */
    void place() {
        Dimension size = banner.getPreferredSize();
        int width = Math.min(size.width, Math.max(0, pane.getWidth() - Ui.px(48)));
        banner.setBounds((pane.getWidth() - width) / 2, (pane.getHeight() - size.height) / 2, width, size.height);
    }
}
