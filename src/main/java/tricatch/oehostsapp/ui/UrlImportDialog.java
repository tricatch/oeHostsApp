package tricatch.oehostsapp.ui;

import tricatch.oehostsapp.hosts.HostsRules;
import tricatch.oehostsapp.hosts.UrlImport;
import tricatch.oehostsapp.store.Store;

import javax.swing.*;
import java.awt.*;
import java.awt.datatransfer.DataFlavor;
import java.util.List;
import java.util.function.Consumer;

/**
 * The oeHosts import menu's "another oeHostsApp (URL)": a URL field (filled from the clipboard when
 * it holds a share URL), Import and Close. The profile is fetched off the event thread
 * ({@link UrlImport}), checked like an imported file ({@link HostsRules#problems}) and added at the
 * end of the list, not selected, a taken name getting a " (n)" suffix. While the other PC has not
 * answered about this device yet the button reads "Try again".
 */
final class UrlImportDialog {

    private UrlImportDialog() {}

    /** {@code flush} saves the editors' pending edits before the store changes; {@code added} opens the new profile. */
    static void open(AppContext ctx, Runnable flush, Consumer<Store.Item> added) {
        OeDialog.open(ctx, ctx.m("app.import.url.title"), d -> {
            JComponent desc = OeDialog.note(ctx.m("app.import.url.desc"));
            Dialogs.fixWidth(desc, 520);
            JTextField url = Ui.formField(new JTextField(clipboardUrl()), "");
            url.setColumns(48);
            url.putClientProperty("JTextField.placeholderText", ctx.m("app.import.url.placeholder"));
            JTextPane status = (JTextPane) OeDialog.note(" ");
            Dialogs.fixWidth(status, 520);
            d.body(OeDialog.stack(12, desc, url, status));

            JButton[] go = {null};
            boolean[] busy = {false};
            Runnable run = () -> {
                if (busy[0]) return;
                UrlImport.Target t = UrlImport.parse(url.getText());
                if (t == null) {
                    error(status, ctx.m("app.import.url.error.format"));
                    return;
                }
                busy[0] = true;
                go[0].setEnabled(false);
                url.setEnabled(false);
                show(status, ctx.m("app.import.url.fetching"), Ui.MUTED);
                Thread.ofVirtual().name("url-import").start(() -> {
                    UrlImport.Profile p = null;
                    UrlImport.Failure f = null;
                    try {
                        p = UrlImport.fetch(UrlImport.client(), t);
                    } catch (UrlImport.FailedException e) {
                        f = e.failure;
                    }
                    UrlImport.Profile got = p;
                    UrlImport.Failure failed = f;
                    SwingUtilities.invokeLater(() -> {
                        busy[0] = false;
                        go[0].setEnabled(true);
                        url.setEnabled(true);
                        if (!d.isDisplayable()) return;
                        if (failed != null) {
                            go[0].setText(ctx.m(failed == UrlImport.Failure.PENDING ? "app.import.url.retry" : "btn.import"));
                            error(status, ctx.m("app.import.url.error." + failed.code));
                            return;
                        }
                        go[0].setText(ctx.m("btn.import"));
                        List<HostsRules.Problem> problems = HostsRules.problems(got.content());
                        if (!problems.isEmpty()) {
                            HostsRules.Problem pr = problems.get(0);
                            error(status, ctx.m("app.import.url.error.invalid",
                                    ctx.m(pr.key(), String.valueOf(pr.line() + 1))));
                            return;
                        }
                        flush.run();
                        List<Store.Item> stored = ctx.store(s -> s.addItems(Store.Kind.HOSTS,
                                List.of(new Store.NewItem(null, got.name(), got.content()))));
                        if (stored == null || stored.isEmpty()) return;
                        d.dispose();
                        added.accept(stored.get(0));
                        ctx.toast(ctx.m("app.import.url.done", stored.get(0).name));
                    });
                });
            };
            go[0] = d.button(ctx.m("btn.import"), true, run);
            d.button(ctx.m("btn.close"), false, d::dispose);
            url.addActionListener(e -> run.run());
        });
    }

    /** A message in red under the field. */
    private static void error(JTextPane status, String text) {
        show(status, text, new Color(0x842029));
    }

    /** Puts {@code text} (our own messages only) under the field and lets the dialog grow to fit it. */
    private static void show(JTextPane status, String text, Color color) {
        status.setForeground(color);
        status.setText(text);
        status.setPreferredSize(null);
        Dialogs.fixWidth(status, 520);
        Window w = SwingUtilities.getWindowAncestor(status);
        if (w != null) {
            int width = w.getWidth();
            w.pack();
            w.setSize(Math.max(width, w.getWidth()), w.getHeight());
        }
    }

    /** The clipboard's text when it is a share URL, else empty. */
    private static String clipboardUrl() {
        try {
            Object v = Toolkit.getDefaultToolkit().getSystemClipboard().getData(DataFlavor.stringFlavor);
            if (v instanceof String s && UrlImport.parse(s) != null) return s.strip();
        } catch (Exception ignored) {
            // nothing usable on the clipboard
        }
        return "";
    }
}
