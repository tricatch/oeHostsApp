package tricatch.oehostsapp.ui;

import tricatch.oehostsapp.store.Store;

import javax.swing.*;
import javax.swing.border.CompoundBorder;
import javax.swing.border.LineBorder;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import java.awt.*;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowEvent;
import java.awt.event.WindowFocusListener;
import java.awt.image.BaseMultiResolutionImage;
import java.util.ArrayList;
import java.util.List;

/**
 * The icon in the Windows notification area / macOS menu bar and the small panel it opens: the
 * oeHosts profiles (top), the launcher's main options with the rest folded (middle), and the Chrome
 * launch button with a menu of the other actions (bottom).
 *
 * <p>The panel holds no state of its own. It is built again from the window's screens every time it
 * opens, and every change goes through them: a profile through {@link HostsTab#toggleProfile}, an
 * option by flipping the launcher's own switch ({@link Switch#click}) or typing into its field. So
 * the main window and the panel always show the same selection and options.
 *
 * <p>The OS tray menu ({@link PopupMenu}) can only hold plain menu items, so the panel is an
 * undecorated Swing window placed next to the icon, which hides when it loses the focus.
 */
final class TrayPanel {

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(TrayPanel.class);
    private static final int WIDTH = 340;
    /** The profile list scrolls beyond this height. */
    private static final int LIST_MAX_H = 420;
    /** A click on the icon this soon after the panel hid (that click took its focus) does not reopen it. */
    private static final long REOPEN_GUARD_MS = 350;

    private static TrayIcon icon;
    private static JDialog panel;
    /** macOS: the clear windows under the open panel, one per screen, that catch a click outside it. */
    private static final List<Window> backdrops = new ArrayList<>();
    private static long hiddenAt;
    /** Two toggles this close together come from one click (a mouse event and an action). */
    private static final long SAME_CLICK_MS = 200;
    private static long toggledAt;
    /** Whether the folded options are shown; kept while the app runs. */
    private static boolean expanded;

    private TrayPanel() {}

    /** Puts the icon in the tray when the OS has one. EDT only; once per run. */
    static void install() {
        if (icon != null) return;
        if (!SystemTray.isSupported()) {
            LOG.warn("no tray icon: the system tray is not supported here");
            return;
        }
        SystemTray tray = SystemTray.getSystemTray();
        Dimension size = tray.getTrayIconSize();
        // The icon at the tray's size and at the display scales above it, so it stays sharp at 125-200%.
        List<Image> sizes = new ArrayList<>();
        for (double s : new double[]{1, 1.25, 1.5, 2, 2.5, 3}) sizes.add(Ui.appIcon((int) Math.round(size.width * s), false));
        TrayIcon ti = new TrayIcon(new BaseMultiResolutionImage(sizes.toArray(new Image[0])), "oeHostsApp");
        ti.setImageAutoSize(false);
        // A left click opens the panel. Windows: a right click shows the panel's ⋮ menu at the pointer
        // (the same Swing menu, not the OS one, so both look alike), so the app can be quit from the
        // icon itself. macOS: every click opens the panel. Windows sends the action on a double click,
        // which opens the window; macOS may send it for a click instead of (or as well as) the mouse
        // event, and toggle() ignores the second of two.
        ti.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseReleased(MouseEvent e) {
                // The pointer itself, not the event's position: on Windows at a display scale above
                // 100% a tray icon's event carries unscaled device pixels, far to the right.
                PointerInfo pi = MouseInfo.getPointerInfo();
                Point at = pi == null ? e.getLocationOnScreen() : pi.getLocation();
                if (e.getButton() == MouseEvent.BUTTON3 && !Ui.MAC) SwingUtilities.invokeLater(() -> menuAt(at));
                else if (e.getButton() == MouseEvent.BUTTON1 || Ui.MAC) SwingUtilities.invokeLater(TrayPanel::toggle);
            }
        });
        ti.addActionListener(e -> SwingUtilities.invokeLater(() -> {
            if (Ui.MAC) {
                toggle();
            } else {
                hide();
                MainWindow.bringToFront();
            }
        }));
        try {
            tray.add(ti);
            icon = ti;
            LOG.info("tray icon added ({}x{})", size.width, size.height);
        } catch (AWTException e) {
            LOG.warn("no tray icon: {}", e.getMessage());
            return;
        }
        // macOS: a click on the Dock icon shows the hidden window again.
        if (Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.APP_EVENT_REOPENED)) {
            Desktop.getDesktop().addAppEventListener((java.awt.desktop.AppReopenedListener) e -> MainWindow.bringToFront());
        }
        // macOS: a click outside the panel (another app, the desktop) sends the app to the background;
        // the panel closes then, as menu bar panels do. See show(): it makes the app active first.
        if (Ui.MAC && Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.APP_EVENT_FOREGROUND)) {
            Desktop.getDesktop().addAppEventListener(new java.awt.desktop.AppForegroundListener() {
                @Override
                public void appRaisedToForeground(java.awt.desktop.AppForegroundEvent e) {
                }

                @Override
                public void appMovedToBackground(java.awt.desktop.AppForegroundEvent e) {
                    LOG.debug("tray: app moved to background (panel open: {})", panel != null);
                    SwingUtilities.invokeLater(TrayPanel::hide);
                }
            });
        }
    }

    /**
     * The icon's right-click menu (Windows): {@link #menu} above the pointer. A Swing menu needs a
     * focused window of the app to close when the user clicks elsewhere, so it opens from an empty
     * 1-pixel window there, which goes with it.
     */
    private static void menuAt(Point at) {
        MainWindow w = MainWindow.current();
        if (w == null) return;
        hide();
        JDialog host = new JDialog((Frame) null);
        host.setUndecorated(true);
        host.setAlwaysOnTop(true);
        host.setBackground(new Color(0, 0, 0, 0));
        JPopupMenu m = menu(w.context(), w.hostsTab(), true);
        // At the pointer, as the OS's own tray menus open: the menu's bottom-left corner on it (its
        // bottom-right when it would run off the screen's right end, its top when off the top).
        Dimension ms = m.getPreferredSize();
        Rectangle screen = screenOf(at);
        int x = at.x + ms.width <= screen.x + screen.width ? at.x : at.x - ms.width;
        int y = at.y - ms.height >= screen.y ? at.y - ms.height : at.y;
        host.setBounds(Math.max(screen.x, x), y, 1, 1);
        m.addPopupMenuListener(new javax.swing.event.PopupMenuListener() {
            public void popupMenuWillBecomeVisible(javax.swing.event.PopupMenuEvent e) {
            }

            public void popupMenuWillBecomeInvisible(javax.swing.event.PopupMenuEvent e) {
                SwingUtilities.invokeLater(host::dispose);
            }

            public void popupMenuCanceled(javax.swing.event.PopupMenuEvent e) {
            }
        });
        host.setVisible(true);
        host.toFront();
        host.requestFocus();
        m.show(host, 0, 0);
    }

    /**
     * The panel's ⋮ menu and the icon's right-click menu, in one style: Chrome on its default
     * profile (the right-click menu also launches with the options, which the panel has as its
     * button), then the window and quitting.
     */
    private static JPopupMenu menu(AppContext ctx, HostsTab hosts, boolean withLaunch) {
        JPopupMenu m = new JPopupMenu();
        if (withLaunch) m.add(item(ctx.m("app.chrome.launch.button"), Ui.image("chrome.svg", 14, 14), hosts::launch));
        JMenuItem def = item(ctx.m("app.chrome.default.button"), Ui.image("chrome.svg", 14, 14), hosts::launchDefault);
        def.setToolTipText(ctx.m("app.chrome.default.tooltip"));
        m.add(def);
        m.addSeparator();
        m.add(item(ctx.m("app.tray.open"), Ui.icon("maximize-2", 14, Ui.PREVIEW_TEXT), MainWindow::bringToFront));
        m.add(item(ctx.m("app.tray.quit"), Ui.icon("log-out", 14, Ui.PREVIEW_TEXT), MainWindow::quit));
        return m;
    }

    /** A menu item in the presets' style (rounded BC100 hover); choosing it closes the panel first. */
    private static JMenuItem item(String text, Icon icon, Runnable action) {
        JMenuItem it = new JMenuItem(text, icon);
        it.putClientProperty("FlatLaf.style", "selectionInsets:0,6,0,6; selectionArc:6;"
                + " selectionBackground:#dff2b8; selectionForeground:#3a6b10");
        it.addActionListener(a -> {
            hide();
            action.run();
        });
        return it;
    }

    /** Whether the tray icon is there (the window's close button then hides the window). */
    static boolean installed() {
        return icon != null;
    }

    private static void toggle() {
        long now = System.currentTimeMillis();
        if (now - toggledAt < SAME_CLICK_MS) return;
        toggledAt = now;
        if (panel != null && panel.isVisible()) {
            hide();
            return;
        }
        if (System.currentTimeMillis() - hiddenAt < REOPEN_GUARD_MS) return;
        PointerInfo pi = MouseInfo.getPointerInfo();
        show(pi == null ? null : pi.getLocation());
    }

    private static void hide() {
        for (Window b : backdrops) b.dispose();
        backdrops.clear();
        if (panel == null) return;
        panel.dispose();
        panel = null;
        hiddenAt = System.currentTimeMillis();
    }

    /** The open panel's ⋮ button (screenshot mode opens its menu). */
    private static JButton moreButton;

    /** Screenshot mode: the panel in the middle of the screen, folded or with every option. */
    static void showForShot(boolean withMore) {
        expanded = withMore;
        show(null);
    }

    /** Screenshot mode: the folded panel with the icon's right-click menu (the ⋮ menu plus launch) open over it. */
    static void showMenuForShot() {
        showForShot(false);
        MainWindow w = MainWindow.current();
        if (moreButton == null || w == null) return;
        JPopupMenu m = menu(w.context(), w.hostsTab(), true);
        Dimension ms = m.getPreferredSize();
        m.show(moreButton, moreButton.getWidth() - ms.width, -ms.height - Ui.px(4));
    }

    /** Opens the panel next to {@code at} (the pointer on the icon), or centred when null. */
    private static void show(Point at) {
        MainWindow w = MainWindow.current();
        if (w == null) return;
        hide();
        JDialog d = new JDialog((Frame) null);
        d.setUndecorated(true);
        d.setAlwaysOnTop(true);
        d.setTitle("oeHostsApp");
        d.setIconImages(List.of(Ui.appIcon(16, Ui.MAC), Ui.appIcon(32, Ui.MAC)));
        d.setContentPane(new Content(w.context(), w.hostsTab(), d).root);
        d.getRootPane().registerKeyboardAction(e -> hide(), KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0),
                JComponent.WHEN_IN_FOCUSED_WINDOW);
        d.addWindowFocusListener(new WindowFocusListener() {
            @Override
            public void windowGainedFocus(WindowEvent e) {
                LOG.debug("tray: panel gained focus");
            }

            @Override
            public void windowLostFocus(WindowEvent e) {
                // A preset list or a menu of the panel is its own small window: staying inside the panel.
                Window to = e.getOppositeWindow();
                LOG.debug("tray: panel lost focus to {}", to == null ? "another app" : to.getClass().getSimpleName());
                if (to != null && to.getOwner() == d) return;
                if (panel == d) hide();
            }
        });
        panel = d;
        place(d, at);
        // macOS: a click on a menu bar icon leaves the app inactive, so the panel would not have the
        // focus and could not lose it. The backdrops close it on a click anywhere else whether or not the
        // app became active (macOS 14 and later may refuse the request below); the request, once the
        // panel is showing, gives the panel the keyboard (its search field, Esc) when macOS allows it.
        if (Ui.MAC) showBackdrops();
        d.setVisible(true);
        d.toFront();
        if (Ui.MAC && Desktop.isDesktopSupported() && Desktop.getDesktop().isSupported(Desktop.Action.APP_REQUEST_FOREGROUND)) {
            Desktop.getDesktop().requestForeground(false);
        }
        d.requestFocus();
    }

    /**
     * macOS: a click on the desktop does not make another app active, so neither the focus nor the
     * app's move to the background tells the panel. A clear window on every screen, under the panel,
     * takes that click (and one on another app) and closes the panel, as a menu bar menu does: the
     * click itself goes no further. The menu bar and the Dock stay above it. Fully clear (checked on
     * macOS: it still takes the click).
     */
    private static void showBackdrops() {
        for (GraphicsDevice gd : GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
            JWindow b = new JWindow();
            b.setFocusableWindowState(false);
            b.setAlwaysOnTop(true);
            b.setBackground(new Color(0, 0, 0, 0));
            ((JComponent) b.getContentPane()).setOpaque(false);
            b.setBounds(gd.getDefaultConfiguration().getBounds());
            b.addMouseListener(new MouseAdapter() {
                @Override
                public void mousePressed(MouseEvent e) {
                    LOG.debug("tray: click outside the panel at {},{}", e.getXOnScreen(), e.getYOnScreen());
                    hide();
                }
            });
            b.setVisible(true);
            backdrops.add(b);
            LOG.debug("tray: backdrop {} showing={} opaque={}", b.getBounds(), b.isShowing(), b.isOpaque());
        }
    }

    /** Sizes the panel and puts it next to the icon, inside the screen's usable area. */
    private static void place(JDialog d, Point at) {
        Rectangle usable = usableArea(at);
        fitHeight(d, usable);
        Dimension s = d.getSize();
        if (at == null) {
            d.setLocation(usable.x + (usable.width - s.width) / 2, usable.y + (usable.height - s.height) / 2);
            return;
        }
        Point p = nextToBar(at, s, usable);
        d.setLocation(p.x, p.y);
    }

    /** The open panel's profile list and the height it would like (all rows, up to LIST_MAX_H). */
    private static JScrollPane listScroll;
    private static int listWant;

    /**
     * Packs the panel at its width; on a screen too short for it (a small laptop, the options
     * unfolded) the profile list gives up the difference, down to a few rows, so the launch button
     * stays on screen.
     */
    private static void fitHeight(JDialog d, Rectangle usable) {
        JScrollPane sp = listScroll;
        if (sp != null) sp.setPreferredSize(new Dimension(Ui.px(WIDTH), listWant));
        d.pack();
        int over = d.getHeight() - (usable.height - Ui.px(16));
        if (sp != null && over > 0) {
            sp.setPreferredSize(new Dimension(Ui.px(WIDTH), Math.max(Math.min(listWant, Ui.px(96)), listWant - over)));
            d.pack();
        }
        d.setSize(Ui.px(WIDTH), d.getHeight());
    }

    /**
     * Where a window of size {@code s} goes so that it touches the bar the icon sits in: its edge
     * flush with the taskbar's (or the menu bar's), whichever side of the screen that is, and centred
     * on the pointer along the bar, kept a little inside the screen's ends.
     */
    private static Point nextToBar(Point at, Dimension s, Rectangle usable) {
        int margin = Ui.px(8);
        int right = usable.x + usable.width, bottom = usable.y + usable.height;
        int x = Math.max(usable.x + margin, Math.min(at.x - s.width / 2, right - s.width - margin));
        int y = Math.max(usable.y + margin, Math.min(at.y - s.height / 2, bottom - s.height - margin));
        if (at.y >= bottom) return new Point(x, bottom - s.height);      // taskbar at the bottom
        if (at.y < usable.y) return new Point(x, usable.y);               // menu bar / taskbar at the top
        if (at.x >= right) return new Point(right - s.width, y);          // taskbar on the right
        if (at.x < usable.x) return new Point(usable.x, y);               // taskbar on the left
        // The pointer is not on a bar (a hidden taskbar shown over the screen): above or below it.
        return new Point(x, at.y > usable.y + usable.height / 2 ? bottom - s.height : usable.y);
    }

    /** The whole screen under {@code at}, taskbar included. */
    private static Rectangle screenOf(Point at) {
        for (GraphicsDevice dev : GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
            Rectangle b = dev.getDefaultConfiguration().getBounds();
            if (b.contains(at)) return b;
        }
        return GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice().getDefaultConfiguration().getBounds();
    }

    /** The screen under {@code at} (the main screen when null) without its taskbar or menu bar. */
    private static Rectangle usableArea(Point at) {
        GraphicsConfiguration gc = GraphicsEnvironment.getLocalGraphicsEnvironment().getDefaultScreenDevice().getDefaultConfiguration();
        if (at != null) {
            for (GraphicsDevice dev : GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices()) {
                if (dev.getDefaultConfiguration().getBounds().contains(at)) {
                    gc = dev.getDefaultConfiguration();
                    break;
                }
            }
        }
        Rectangle b = gc.getBounds();
        Insets in = Toolkit.getDefaultToolkit().getScreenInsets(gc);
        return new Rectangle(b.x + in.left, b.y + in.top, b.width - in.left - in.right, b.height - in.top - in.bottom);
    }

    /** What the panel shows, built from the window's current screens. */
    private static final class Content {
        private final AppContext ctx;
        private final HostsTab hosts;
        private final HostsTab.Controls main;
        private final JDialog dialog;
        final JPanel root = new JPanel(new BorderLayout());
        /** This panel's copy of each launcher switch, kept as the launcher's own after each click. */
        private final List<Runnable> syncs = new ArrayList<>();

        Content(AppContext ctx, HostsTab hosts, JDialog dialog) {
            this.ctx = ctx;
            this.hosts = hosts;
            this.main = hosts.controls();
            this.dialog = dialog;
            root.setBackground(Color.WHITE);
            root.setBorder(new LineBorder(new Color(0xb9c0b0), 1));
            JPanel column = new JPanel();
            column.setLayout(new BoxLayout(column, BoxLayout.Y_AXIS));
            column.setOpaque(false);
            column.add(profiles());
            column.add(options());
            root.add(column, BorderLayout.CENTER);
            root.add(launchRow(), BorderLayout.SOUTH);
        }

        // ── Profiles ────────────────────────────────────────────

        private JComponent profiles() {
            JPanel list = new JPanel();
            list.setLayout(new BoxLayout(list, BoxLayout.Y_AXIS));
            list.setBackground(Color.WHITE);
            List<Store.Node> tree = ctx.read(() -> ctx.rawStore().tree(Store.Kind.HOSTS));
            for (Store.Node n : tree) {
                if (n.item() != null) {
                    list.add(profileRow(n.item(), false));
                } else if (n.folder() != null) {
                    list.add(folderRow(n.folder().name, n.children()));
                    for (Store.Item it : n.children()) list.add(profileRow(it, true));
                }
            }
            if (list.getComponentCount() == 0) {
                JLabel empty = new JLabel(ctx.m("app.tray.empty"));
                empty.setFont(Ui.font(Font.PLAIN, 12.5f));
                empty.setForeground(Ui.MUTED);
                empty.setBorder(Ui.pad(10, 14, 10, 14));
                list.add(empty);
            }
            JScrollPane sp = new JScrollPane(list, ScrollPaneConstants.VERTICAL_SCROLLBAR_AS_NEEDED,
                    ScrollPaneConstants.HORIZONTAL_SCROLLBAR_NEVER);
            sp.setBorder(null);
            sp.getVerticalScrollBar().setUnitIncrement(Ui.px(16));
            Dimension pref = list.getPreferredSize();
            listWant = Math.min(pref.height + Ui.px(2), Ui.px(LIST_MAX_H));
            sp.setPreferredSize(new Dimension(Ui.px(WIDTH), listWant));
            listScroll = sp;

            JPanel section = new JPanel(new BorderLayout());
            section.setOpaque(false);
            section.add(sectionHead(ctx.m("hosts.sidebar.header")), BorderLayout.NORTH);
            section.add(sp, BorderLayout.CENTER);
            section.setAlignmentX(Component.LEFT_ALIGNMENT);
            return section;
        }

        /** Re-colours the folder icons after a profile is flipped here. */
        private final List<Runnable> folderIcons = new ArrayList<>();
        /** Which profiles are on, as this panel last saw them (the store's items are not changed here). */
        private final java.util.Map<String, Boolean> on = new java.util.HashMap<>();

        /** A folder's open-folder icon (green while one of its profiles is on, as in the oeHosts list) and name. */
        private JComponent folderRow(String name, List<Store.Item> kids) {
            JLabel l = new JLabel(Ui.plain(name), null, SwingConstants.LEFT);
            l.setFont(Ui.font(Font.PLAIN, 13f));
            l.setForeground(Ui.TEXT);
            l.setIconTextGap(Ui.px(8));
            l.setBorder(Ui.pad(6, 14, 2, 14));
            Runnable paint = () -> {
                boolean any = kids.stream().anyMatch(i -> on.getOrDefault(i.id, i.selected));
                l.setIcon(Ui.icon("folder-open", 16, any ? Ui.BC500 : new Color(0x5e6158)));
            };
            paint.run();
            folderIcons.add(paint);
            return fullWidth(l, 30);
        }

        private void flip(Switch sw, Store.Item item) {
            boolean now = hosts.toggleProfile(item.id);
            sw.setOn(now);
            on.put(item.id, now);
            folderIcons.forEach(Runnable::run);
        }

        /** A profile's name and, at the right end, its switch; a click anywhere on the row flips it. */
        private JComponent profileRow(Store.Item item, boolean inFolder) {
            JPanel row = new JPanel();
            row.setLayout(new BoxLayout(row, BoxLayout.X_AXIS));
            row.setBackground(Color.WHITE);
            row.setBorder(Ui.pad(4, inFolder ? 30 : 14, 4, 14));
            Switch sw = new Switch(item.selected, Ui.BC500);
            // The same icons as the oeHosts list: the file icon, and a temporary share URL's clock and
            // the share icon before the switch.
            JLabel icon = new JLabel(Ui.icon("file", 15, new Color(0x8a8d83)));
            JLabel name = new JLabel(Ui.plain(item.name));
            name.setFont(Ui.font(Font.PLAIN, 13f));
            name.setForeground(Ui.TEXT);
            row.add(icon);
            row.add(Box.createHorizontalStrut(Ui.px(8)));
            row.add(name);
            row.add(Box.createHorizontalGlue());
            row.add(Box.createHorizontalStrut(Ui.px(8)));
            if (tricatch.oehostsapp.web.ShareServer.temp().current(item.id) != null) {
                JLabel clock = new JLabel(Ui.icon("clock", 13, Ui.BC500)) {
                    @Override
                    public String getToolTipText(MouseEvent e) {
                        tricatch.oehostsapp.web.TempShares.Share sh = tricatch.oehostsapp.web.ShareServer.temp().current(item.id);
                        if (sh == null) return ctx.m("app.share.temp.ended");
                        long min = (tricatch.oehostsapp.web.ShareServer.temp().remaining(sh).toSeconds() + 59) / 60;
                        return ctx.m("app.share.temp.badge", min);
                    }
                };
                clock.setToolTipText("");
                row.add(clock);
                row.add(Box.createHorizontalStrut(Ui.px(6)));
            }
            if (item.shared) {
                JLabel shared = new JLabel(Ui.icon("share-2", 13, Ui.BC500));
                shared.setToolTipText(ctx.m("app.share.shared"));
                row.add(shared);
                row.add(Box.createHorizontalStrut(Ui.px(6)));
            }
            row.add(sw);
            // The panel's switch only shows the result: the profile is flipped by the oeHosts screen.
            sw.onChange(on -> flip(sw, item));
            row.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            row.addMouseListener(new MouseAdapter() {
                @Override
                public void mousePressed(MouseEvent e) {
                    if (SwingUtilities.isLeftMouseButton(e)) flip(sw, item);
                }

                @Override
                public void mouseEntered(MouseEvent e) {
                    row.setBackground(Ui.ICON_HOVER_BG);
                }

                @Override
                public void mouseExited(MouseEvent e) {
                    row.setBackground(Color.WHITE);
                }
            });
            return fullWidth(row, 30);
        }

        // ── Options ─────────────────────────────────────────────

        private JComponent options() {
            JPanel col = new JPanel();
            col.setLayout(new BoxLayout(col, BoxLayout.Y_AXIS));
            col.setOpaque(false);
            col.setBorder(Ui.topLine());
            col.setAlignmentX(Component.LEFT_ALIGNMENT);
            JPanel head = new JPanel(new BorderLayout());
            head.setOpaque(false);
            col.add(fullWidth(head, 32));
            // Shown first: the start URL and how host names reach Chrome (with the proxy's sub-options).
            col.add(fieldOption(main.url(), ctx.m("hosts.chrome.open.label"), main.urlField(), ctx.m("hosts.url.placeholder"), false));
            col.add(fullWidth(switchOption(main.hrr(), "--host-resolver-rules"), 34));
            col.add(fullWidth(switchOption(main.proxy(), "--proxy-server"), 34));
            col.add(proxySubRow());

            // Folded: the rest.
            JPanel more = new JPanel();
            more.setLayout(new BoxLayout(more, BoxLayout.Y_AXIS));
            more.setOpaque(false);
            more.setAlignmentX(Component.LEFT_ALIGNMENT);
            more.add(fullWidth(switchOption(main.incognito(), "--incognito"), 34));
            more.add(fullWidth(switchOption(main.devTools(), "--auto-open-devtools-for-tabs"), 34));
            more.add(fieldOption(main.ua(), ctx.m("hosts.ua.label"), main.uaField(), ctx.m("hosts.ua.placeholder"), true));
            more.setVisible(expanded);

            // Icon only; the tooltip says what it does. A double chevron, so it is not taken for the
            // single one of the select field just below.
            JButton toggle = new JButton();
            toggle.setFocusable(false);
            toggle.putClientProperty("JButton.buttonType", "toolBarButton");
            toggle.putClientProperty("FlatLaf.style", "arc:6; hoverBackground:#f1f5ec; pressedBackground:#dff2b8; margin:3,5,3,5");
            Runnable label = () -> {
                toggle.setToolTipText(ctx.m(expanded ? "app.tray.options.less" : "app.tray.options.more"));
                toggle.setIcon(Ui.icon(expanded ? "chevrons-down-up" : "chevrons-down", 16, Ui.MUTED));
            };
            label.run();
            toggle.addActionListener(e -> {
                expanded = !expanded;
                more.setVisible(expanded);
                label.run();
                // Grows or shrinks from the edge away from the icon.
                Point before = dialog.getLocation();
                int oldH = dialog.getHeight();
                Rectangle usable = usableArea(before);
                fitHeight(dialog, usable);
                boolean low = before.y + oldH / 2 > usable.y + usable.height / 2;
                int y = low ? before.y + oldH - dialog.getHeight() : before.y;
                dialog.setLocation(before.x, Math.max(usable.y, y));
            });
            // The section title on the left, the fold/unfold button at the right end of the same line.
            JLabel title = new JLabel(ctx.m("hosts.chrome.launcher").toUpperCase());
            title.setFont(Ui.font(Font.BOLD, 11f));
            title.setForeground(Ui.MUTED);
            head.setBorder(Ui.pad(6, 14, 0, 8));
            head.add(title, BorderLayout.WEST);
            JPanel right = new JPanel(new GridBagLayout());
            right.setOpaque(false);
            right.add(toggle);
            head.add(right, BorderLayout.EAST);

            col.add(more);
            col.add(Box.createVerticalStrut(Ui.px(4)));
            syncAll();
            return col;
        }

        /**
         * The options under {@code --proxy-server}, as in the launcher: the Network tab switch, and
         * the development DNS switch with its server field. Smaller and indented under the label;
         * on two lines here, as the panel is narrow.
         */
        private JComponent proxySubRow() {
            JPanel rows = new JPanel();
            rows.setLayout(new BoxLayout(rows, BoxLayout.Y_AXIS));
            rows.setOpaque(false);
            rows.setAlignmentX(Component.LEFT_ALIGNMENT);
            JPanel network = subRow();
            subSwitch(network, main.network(), "app.chrome.network", "app.chrome.options.network");
            network.add(Box.createHorizontalGlue());
            rows.add(fullWidth(network, 30));
            JPanel row = subRow();
            subSwitch(row, main.devDns(), "app.chrome.devdns.short", "app.chrome.options.devdns");
            row.add(Box.createHorizontalStrut(Ui.px(8)));
            JTextField mainField = main.devDnsField();
            JTextField f = new JTextField(mainField.getText());
            f.setFont(Ui.font(Font.PLAIN, 12f));
            f.putClientProperty("JTextField.placeholderText", ctx.m("app.chrome.devdns.placeholder"));
            f.putClientProperty("FlatLaf.style", "arc:6; focusedBorderColor:#a8d878; borderColor:#dee2e6; margin:2,6,2,6");
            f.setPreferredSize(new Dimension(Ui.px(80), Ui.px(26)));
            f.setMaximumSize(new Dimension(Integer.MAX_VALUE, Ui.px(26)));
            row.add(f);
            Runnable mark = () -> {
                // The launcher checks the address; its red outline and tooltip are shown here too.
                f.putClientProperty("JComponent.outline", mainField.getClientProperty("JComponent.outline"));
                f.setToolTipText(mainField.getToolTipText());
            };
            mirror(f, mainField, mark);
            syncs.add(() -> {
                f.setEnabled(mainField.isEnabled());
                mark.run();
            });
            rows.add(fullWidth(row, 32));
            return rows;
        }

        private static JPanel subRow() {
            JPanel row = new JPanel();
            row.setLayout(new BoxLayout(row, BoxLayout.X_AXIS));
            row.setOpaque(false);
            // 14 row + 28 switch + 8 gap: under the parent's label.
            row.setBorder(Ui.pad(2, 14 + 28 + 8, 2, 14));
            return row;
        }

        private void subSwitch(JPanel row, Switch mainSw, String labelKey, String tipKey) {
            Switch sw = new Switch(mainSw.isOn(), Ui.BC500, 0.8f);
            JLabel l = new JLabel(ctx.m(labelKey));
            l.setFont(Ui.font(Font.PLAIN, 12f));
            l.setForeground(Ui.PREVIEW_TEXT);
            String tip = ctx.m(tipKey);
            sw.setToolTipText(tip);
            l.setToolTipText(tip);
            row.add(sw);
            row.add(Box.createHorizontalStrut(Ui.px(6)));
            row.add(l);
            sw.onChange(on -> {
                mainSw.click();
                syncAll();
            });
            syncs.add(() -> {
                sw.setOn(mainSw.isOn());
                sw.setEnabled(mainSw.isEnabled());
                l.setEnabled(mainSw.isEnabled());
            });
        }

        /** Copies what is typed in {@code f} into the launcher's {@code mainField}, then runs {@code after}. */
        private static void mirror(JTextField f, JTextField mainField, Runnable after) {
            f.getDocument().addDocumentListener(new DocumentListener() {
                void ch() {
                    if (!mainField.getText().equals(f.getText())) mainField.setText(f.getText());
                    after.run();
                }

                public void insertUpdate(DocumentEvent e) {
                    ch();
                }

                public void removeUpdate(DocumentEvent e) {
                    ch();
                }

                public void changedUpdate(DocumentEvent e) {
                }
            });
        }

        /** A copy of one launcher switch; a click flips the launcher's own, then every copy follows it. */
        private JComponent switchOption(Switch mainSw, String text) {
            Switch sw = new Switch(mainSw.isOn(), Ui.BC500);
            JLabel l = new JLabel(text);
            l.setFont(Ui.font(Font.PLAIN, 12.5f));
            l.setForeground(Ui.PREVIEW_TEXT);
            JPanel row = new JPanel();
            row.setLayout(new BoxLayout(row, BoxLayout.X_AXIS));
            row.setOpaque(false);
            row.setBorder(Ui.pad(6, 14, 6, 14));
            row.add(sw);
            row.add(Box.createHorizontalStrut(Ui.px(8)));
            row.add(l);
            row.add(Box.createHorizontalGlue());
            sw.onChange(on -> {
                mainSw.click();
                syncAll();
            });
            syncs.add(() -> {
                sw.setOn(mainSw.isOn());
                sw.setEnabled(mainSw.isEnabled());
            });
            return row;
        }

        /** A launcher switch with its text field: the field writes into the launcher's own field. */
        private JComponent fieldOption(Switch mainSw, String text, JTextField mainField, String placeholder, boolean ua) {
            JPanel row = (JPanel) switchOption(mainSw, text);
            JTextField f = new JTextField(mainField.getText());
            f.setFont(Ui.font(Font.PLAIN, 12.5f));
            f.putClientProperty("JTextField.placeholderText", placeholder);
            f.putClientProperty("FlatLaf.style", "arc:6; focusedBorderColor:#a8d878; borderColor:#dee2e6; margin:3,8,3,8");
            f.setPreferredSize(new Dimension(Ui.px(100), Ui.px(28)));
            f.setMaximumSize(new Dimension(Integer.MAX_VALUE, Ui.px(28)));
            f.setCaretPosition(0);
            JButton arrow = hosts.presetArrowFor(f, ua);
            row.remove(row.getComponentCount() - 1); // the glue: the field fills the row instead
            row.add(Box.createHorizontalStrut(Ui.px(8)));
            row.add(f);
            mirror(f, mainField, () -> {});
            syncs.add(() -> {
                f.setEnabled(mainSw.isOn());
                arrow.setEnabled(mainSw.isOn());
            });
            return fullWidth(row, 40);
        }

        private void syncAll() {
            for (Runnable r : syncs) r.run();
        }

        // ── Launch ──────────────────────────────────────────────

        /** Launch with the options, and a menu of the other actions next to it. */
        private JComponent launchRow() {
            JPanel row = new JPanel(new BorderLayout(Ui.px(6), 0));
            row.setOpaque(true);
            row.setBackground(new Color(0xf1f3f5));
            row.setBorder(new CompoundBorder(Ui.topLine(), Ui.pad(12, 12, 12, 12)));
            JButton launch = Ui.primaryStrong(ctx.m("app.chrome.launch.button"), Ui.image("chrome.svg", 15, 15), () -> {
                hide();
                hosts.launch();
            });
            launch.setPreferredSize(new Dimension(Ui.px(10), Ui.px(34)));
            row.add(launch, BorderLayout.CENTER);
            JButton[] more = {null};
            // Opens upward, right-aligned with the button: the panel's bottom is at the taskbar.
            more[0] = Ui.secondary(null, "ellipsis-vertical", () -> {
                JPopupMenu m = menu(ctx, hosts, false);
                Dimension ms = m.getPreferredSize();
                m.show(more[0], more[0].getWidth() - ms.width, -ms.height - Ui.px(4));
            });
            moreButton = more[0];
            more[0].setToolTipText(ctx.m("app.tray.more"));
            Dimension square = new Dimension(Ui.px(38), Ui.px(34));
            more[0].setPreferredSize(square);
            row.add(more[0], BorderLayout.EAST);
            return row;
        }

        // ── Pieces ──────────────────────────────────────────────

        private static JComponent sectionHead(String text) {
            JLabel l = new JLabel(text.toUpperCase());
            l.setFont(Ui.font(Font.BOLD, 11f));
            l.setForeground(Ui.MUTED);
            l.setBorder(Ui.pad(10, 14, 4, 14));
            return fullWidth(l, 28);
        }

        /** Stretches {@code c} across the column at a fixed height (BoxLayout would grow it otherwise). */
        private static JComponent fullWidth(JComponent c, int h) {
            c.setAlignmentX(Component.LEFT_ALIGNMENT);
            c.setMaximumSize(new Dimension(Integer.MAX_VALUE, Ui.px(h)));
            c.setPreferredSize(new Dimension(Ui.px(10), Ui.px(h)));
            return c;
        }
    }
}
