package tricatch.oehostsapp.ui;

import tricatch.oehostsapp.proxy.Blocking;
import tricatch.oehostsapp.proxy.ForwardProxy;
import tricatch.oehostsapp.proxy.HostList;

import javax.swing.*;
import java.awt.*;
import java.util.List;

import static tricatch.oehostsapp.ui.SettingsKit.*;

/**
 * Blocked domains in the Network tab's navbar, next to Rewrite: one button of two halves,
 * {@code [on/off | list]}, and the right-click item that blocks a row's domain or lifts that. The
 * list is a dialog put in force by Apply: a change closes the proxy service's connections.
 */
final class BlockControls {

    private static final int BODY_WIDTH = 520, LIST_HEIGHT = 200;

    private final AppContext ctx;
    final JPanel panel;
    private final JButton toggle;
    private final JButton settings;

    BlockControls(AppContext ctx) {
        this.ctx = ctx;
        toggle = Ui.navPairButton(null, this::toggle);
        settings = Ui.navPairButton(ctx.m("app.block.settings"), this::open);
        panel = Ui.navPair(toggle, settings);
        ctx.onSettingsChanged(this::refresh);
        refresh();
    }

    void refresh() {
        boolean on = ctx.settings(s -> s.blocking.enabled);
        Color color = on ? Ui.BC700 : Ui.NAV_ICON, hover = on ? color : Ui.NAV_ICON_HOVER;
        showIcon(toggle, "ban", color, hover);
        showIcon(settings, "ban-cog", color, hover);
        panel.putClientProperty(Ui.NAV_ON, on);
        toggle.setToolTipText(ctx.m(on ? "app.block.toggle.on" : "app.block.toggle.off"));
        panel.repaint();
    }

    private static void showIcon(JButton b, String icon, Color color, Color hover) {
        b.setIcon(Ui.icon(icon, 15, color));
        b.setRolloverIcon(Ui.icon(icon, 15, hover));
        b.setDisabledIcon(Ui.icon(icon, 15, Ui.NAV_ICON_DISABLED));
    }

    private void toggle() {
        boolean on = !ctx.settings(s -> s.blocking.enabled);
        String hosts = ctx.settings(s -> s.blocking.hosts);
        save(on, hosts, () -> {
            if (on && HostList.parse(hosts).isEmpty()) open(); // switched on with nothing to block: ask for the domains
            else ctx.toast(ctx.m(on ? "app.block.turned.on" : "app.block.turned.off"));
        });
    }

    /** Stores and puts in force off the event thread, then runs {@code done} on it; false when it was not stored. */
    private boolean save(boolean on, String hosts, Runnable done) {
        HostList before = Blocking.effective();
        if (!ctx.saveSettings(s -> {
            s.blocking.enabled = on;
            s.blocking.hosts = hosts;
        })) return false;
        ctx.fireSettingsChanged();
        toggle.setEnabled(false);
        Thread.ofVirtual().name("block-apply").start(() -> {
            try {
                Blocking.apply(before);
            } finally {
                SwingUtilities.invokeLater(() -> {
                    toggle.setEnabled(true);
                    if (ForwardProxy.state() == ForwardProxy.State.FAILED) ctx.toast(ctx.m("app.ssl.apply.failed"));
                    else done.run();
                });
            }
        });
        return true;
    }

    // ── Right-click ─────────────────────────────────────────────

    /** Blocks {@code rowHost}'s domain (turning the switch on), or lifts that; disabled with the reason when neither can be done here. */
    JMenuItem menuItem(String rowHost) {
        String host = Blocking.name(rowHost);
        boolean on = ctx.settings(s -> s.blocking.enabled);
        String text = ctx.settings(s -> s.blocking.hosts);
        HostList list = HostList.parse(text);
        String key;
        Runnable action = null;
        if (host.isEmpty() || host.equals("-") || !HostList.valid(host)) {
            key = "app.block.menu.unsupported";
        } else if (list.excludes(host)) {
            key = "app.block.menu.excluded";
        } else if (on && list.matches(host)) {
            String next = HostList.without(text, host);
            boolean lifted = !HostList.parse(next).matches(host);
            key = lifted ? "app.block.menu.remove" : "app.block.menu.listed";
            if (lifted) action = () -> save(true, next, () -> ctx.toast(ctx.m("app.block.removed")));
        } else {
            key = on ? "app.block.menu.add" : list.matches(host) ? "app.block.toggle.off" : "app.block.menu.add.on";
            action = () -> save(true, HostList.with(text, host), () -> ctx.toast(ctx.m("app.block.added")));
        }
        Runnable run = action;
        JMenuItem item = new JMenuItem(ctx.m(key), Ui.icon("ban", 14, run != null ? Ui.BC700 : Ui.NAV_ICON_DISABLED));
        item.putClientProperty("FlatLaf.style", MonitorTab.MENU_STYLE);
        item.setEnabled(run != null);
        if (run != null) item.addActionListener(e -> run.run());
        return item;
    }

    // ── The list ────────────────────────────────────────────────

    void open() {
        OeDialog.open(ctx, ctx.m("app.block.settings"), this::build);
    }

    private void build(OeDialog dialog) {
        CodeEditor editor = new CodeEditor(null);
        editor.lineHighlighting(HostList::valid);
        editor.setText(ctx.settings(s -> s.blocking.hosts));
        JLabel status = SettingsKit.status();
        dialog.body(form(editor));
        dialog.footerLeft(status);
        dialog.button(ctx.m("app.ssl.apply"), true, () -> {
            String next = editor.getText();
            List<Integer> bad = HostList.problems(next);
            if (!bad.isEmpty()) {
                editor.goTo(bad.get(0) - 1, 0);
                error(status, ctx.m("app.ssl.invalid", bad.get(0)));
                return;
            }
            boolean on = ctx.settings(s -> s.blocking.enabled);
            if (save(on, next, () -> ctx.toast(ctx.m(on ? "app.ssl.applied" : "app.block.saved.off")))) dialog.dispose();
        });
        dialog.button(ctx.m("btn.cancel"), false, dialog::dispose);
        SwingUtilities.invokeLater(editor.area::requestFocusInWindow);
    }

    JComponent form(CodeEditor editor) {
        JTextPane about = desc(ctx.m("app.block.desc"));
        Dialogs.fixWidth(about, BODY_WIDTH);
        JTextPane syntax = desc(ctx.m("app.block.syntax"));
        Dialogs.fixWidth(syntax, BODY_WIDTH);
        JComponent box = framed(editor.scroll);
        box.setPreferredSize(Ui.dim(BODY_WIDTH, LIST_HEIGHT));
        JPanel p = new JPanel(new BorderLayout(0, Ui.px(8)));
        p.setOpaque(false);
        p.add(OeDialog.stack(14, about, label(ctx.m("app.ssl.domains"))), BorderLayout.NORTH);
        p.add(box, BorderLayout.CENTER);
        p.add(syntax, BorderLayout.SOUTH);
        return p;
    }
}
