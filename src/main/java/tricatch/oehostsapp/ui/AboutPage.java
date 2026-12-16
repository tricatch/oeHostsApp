package tricatch.oehostsapp.ui;

import tricatch.oehostsapp.BuildInfo;
import tricatch.oehostsapp.OeHostsApp;
import tricatch.oehostsapp.update.Update;

import javax.swing.*;
import java.awt.*;

import static tricatch.oehostsapp.ui.SettingsKit.*;

/** Settings → General → about: versions, license, source, and the app update ({@link Update}). */
final class AboutPage {

    static final String REPO_URL = "https://github.com/tricatch/oeHostsApp";

    private final SettingsTab tab;
    private final AppContext ctx;
    /** The update row, lit up by {@link #highlightUpdate}. */
    private final Glow updateRow = new Glow();

    AboutPage(SettingsTab tab) {
        this.tab = tab;
        this.ctx = tab.ctx();
    }

    JComponent build() {
        JTextField[] v = new JTextField[4];
        String proxyVer = BuildInfo.dependency("io.github.tricatch:oe-proxy");
        JPanel info = table(new String[][]{
                {"oeHostsApp", OeHostsApp.version()},
                {"oe-proxy", proxyVer == null ? "-" : proxyVer},
                {"Java", System.getProperty("java.version") + " (" + System.getProperty("java.vendor") + ")"},
                {"OS", System.getProperty("os.name") + " " + System.getProperty("os.version") + " (" + System.getProperty("os.arch") + ")"}}, v);
        // The app's own license and source, as rows of the same table.
        tableRow(info, v.length, ctx.m("app.settings.about.license"), badge("MIT", LicensesPage.MIT[0], LicensesPage.MIT[1]));
        tableRow(info, v.length + 1, "GitHub", link(ctx, REPO_URL.substring("https://".length()), REPO_URL));
        tableRow(info, v.length + 2, ctx.m("app.settings.about.update"), updateRow());
        // The glow's padding reaches into the column gap and the row's margins, so the row's text
        // stays in line with the values above.
        GridBagLayout grid = (GridBagLayout) info.getLayout();
        GridBagConstraints c = grid.getConstraints(updateRow);
        c.insets = new Insets(c.insets.top - Ui.px(Glow.PAD_V), c.insets.left - Ui.px(Glow.PAD_H),
                c.insets.bottom - Ui.px(Glow.PAD_V), c.insets.right);
        grid.setConstraints(updateRow, c);
        return page(info);
    }

    /**
     * Scrolls the update row into view and lights it up for a moment: the navbar's update button
     * opens this page, and when it is already shown that is the only sign the click was taken.
     */
    void highlightUpdate() {
        // After the layout: the page may have been built and shown just now.
        SwingUtilities.invokeLater(() -> {
            updateRow.scrollRectToVisible(new Rectangle(updateRow.getSize()));
            updateRow.flash();
        });
    }

    /**
     * The update status (checked at start, {@link Update}) and its action: check again, or
     * download, install and restart. A run that cannot replace its own jar only names the new version.
     */
    private JComponent updateRow() {
        JPanel row = updateRow;
        Runnable refresh = () -> {
            row.removeAll();
            Update.Status s = Update.status();
            JLabel text = new JLabel();
            text.setFont(Ui.font(Font.PLAIN, 12.5f));
            text.setForeground(Ui.TEXT);
            JComponent action = null;
            JButton check = Ui.secondary(ctx.m("app.update.check"), null, Update::checkInBackground);
            switch (s.state()) {
                case IDLE -> action = check;
                case CHECKING -> text.setText(ctx.m("app.update.checking"));
                case UP_TO_DATE -> {
                    text.setText(ctx.m("app.update.latest"));
                    action = check;
                }
                case FAILED -> {
                    text.setText(ctx.m("app.update.check.failed", s.error()));
                    text.setForeground(Ui.DANGER);
                    action = check;
                }
                case AVAILABLE -> {
                    if (s.error() != null) {
                        text.setText(ctx.m("app.update.failed", s.error()));
                        text.setForeground(Ui.DANGER);
                    } else {
                        text.setText(ctx.m("app.update.available", s.latest()));
                    }
                    action = Update.canSelfUpdate()
                            ? Ui.primary(ctx.m("app.update.install"), null, () -> confirmUpdate(s.latest()))
                            : null;
                }
                case DOWNLOADING -> text.setText(ctx.m("app.update.downloading", s.percent()));
                case RESTARTING -> text.setText(ctx.m("app.update.restarting"));
            }
            if (!text.getText().isEmpty()) {
                row.add(text);
                row.add(Box.createHorizontalStrut(Ui.px(10)));
            }
            boolean available = s.state() == Update.State.AVAILABLE;
            if (available && action == null) {
                JLabel manual = new JLabel(ctx.m("app.update.manual"));
                manual.setFont(Ui.font(Font.PLAIN, 12.5f));
                manual.setForeground(Ui.MUTED);
                row.add(manual);
            }
            if (action != null) row.add(action);
            // The release notes after the action, at the end of the row.
            if (available) {
                row.add(Box.createHorizontalStrut(Ui.px(10)));
                row.add(link(ctx, ctx.m("app.update.notes"), Update.releaseUrl(s.latest())));
            }
            row.revalidate();
            row.repaint();
        };
        refresh.run();
        ctx.listen(Update::onChange, refresh);
        return row;
    }

    private void confirmUpdate(String version) {
        if (!OeDialog.confirm(ctx, ctx.m("app.update.confirm.title"), ctx.m("app.update.confirm", version))) return;
        tab.flushAll();
        Update.updateInBackground(() -> SwingUtilities.invokeLater(MainWindow::quit));
    }

    /** A row that {@link #flash}es: a BC100 fill with a BC300 line, held a moment, then faded out. */
    @SuppressWarnings("serial") // a Swing component, never serialized
    private static final class Glow extends JPanel {
        static final int PAD_V = 2, PAD_H = 8;
        private static final int HOLD_MS = 1200, FADE_MS = 600;

        private final Timer timer = new Timer(30, e -> tick());
        private long start;
        private float alpha;

        Glow() {
            super(new FlowLayout(FlowLayout.LEFT, 0, 0));
            setOpaque(false);
            setBorder(Ui.pad(PAD_V, PAD_H, PAD_V, PAD_H));
        }

        void flash() {
            start = System.currentTimeMillis();
            alpha = 1f;
            timer.restart();
            repaint();
        }

        private void tick() {
            long fading = System.currentTimeMillis() - start - HOLD_MS;
            alpha = fading <= 0 ? 1f : Math.max(0f, 1f - (float) fading / FADE_MS);
            if (alpha == 0f) timer.stop();
            repaint();
        }

        @Override
        protected void paintComponent(Graphics g) {
            if (alpha > 0f) {
                Graphics2D g2 = (Graphics2D) g.create();
                g2.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                g2.setComposite(AlphaComposite.SrcOver.derive(alpha));
                int w = getWidth() - 1, h = getHeight() - 1;
                g2.setColor(Ui.BC100);
                g2.fillRoundRect(0, 0, w, h, Ui.px(12), Ui.px(12));
                g2.setColor(Ui.BC300);
                g2.drawRoundRect(0, 0, w, h, Ui.px(12), Ui.px(12));
                g2.dispose();
            }
            super.paintComponent(g);
        }
    }
}
