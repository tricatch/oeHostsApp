package tricatch.oehostsapp.ui;

import tricatch.oehostsapp.proxy.ProxyRuntime;
import tricatch.oehostsapp.proxy.ServedVhosts;
import tricatch.oehostsapp.proxy.Vhosts;
import tricatch.oehostsapp.store.Store;

import org.fife.ui.rsyntaxtextarea.SyntaxConstants;

import javax.swing.*;
import java.awt.*;
import java.util.List;

/**
 * The oeProxy screen, laid out like proxy.html: vhost sidebar, YAML editor with the schema check
 * of the web page ({@link Vhosts#problems}), and the routes the embedded proxy serves: the merged
 * YAML of the selected vhosts with oeHub's placeholders filled in ({@link ServedVhosts}), and above
 * it the domains left out because the SSL proxy takes them.
 */
@SuppressWarnings("serial") // a Swing component, never serialized
public final class ProxyTab extends JPanel {

    private final AppContext ctx;
    private final ItemPanel items;
    private final CodeEditor merged = new CodeEditor(SyntaxConstants.SYNTAX_STYLE_YAML);
    /** The domains of the selected vhosts that are not served; hidden while there is none. */
    private final JTextArea leftOut = new JTextArea();
    private final JPanel mergedCards = new JPanel(new CardLayout());
    private final JButton btnSaveMerged;
    private final JLabel routesTitle;
    private final JLabel proxyStatus = Ui.metaText(" ");

    public ProxyTab(AppContext ctx) {
        super(new BorderLayout());
        this.ctx = ctx;
        items = new ItemPanel(ctx, new ItemPanel.Spec(Store.Kind.VHOSTS, SyntaxConstants.SYNTAX_STYLE_YAML,
                ItemFiles.VHOST_EXT, "proxy.sidebar.header", "tooltip.new.vhost", "app.tooltip.import.vhost",
                "tooltip.delete.vhost", "confirm.delete.vhost", "editor.select.vhost", "proxy.empty", "proxy.sidebar.count", "proxy.search.placeholder",
                "app.select.cleared.vhosts"),
                new ItemPanel.Hooks() {
                    @Override
                    public ItemPanel.Invalid invalid(String content) {
                        List<Vhosts.Problem> p = Vhosts.problems(content);
                        return p.isEmpty() ? null : new ItemPanel.Invalid(p.get(0).line(), message(p.get(0)));
                    }

                    @Override
                    public void changed() {
                        showMerged();
                    }

                });
        items.bindSaveKey(this);
        btnSaveMerged = Ui.iconButton("copy-plus", ctx.m("tooltip.save.merged"), false, this::saveMerged);
        routesTitle = Ui.caps(ctx.m("proxy.panel.header"));
        merged.setEditable(false);
        merged.area.setBackground(Color.WHITE);
        merged.area.setHighlightCurrentLine(false);

        JSplitPane split = Ui.rightSplit(ctx, items.editorPanel(items.editorCards()), buildRoutes());
        add(Ui.sidebarSplit(ctx, items.sidebar(), split), BorderLayout.CENTER);

        items.render();
        items.openFirst();
        showMerged();
    }

    private JComponent buildRoutes() {
        JPanel p = new JPanel(new BorderLayout());
        p.setBackground(Color.WHITE);
        p.setMinimumSize(new Dimension(Ui.px(360), Ui.px(10)));
        JPanel titleWrap = new JPanel(new GridBagLayout());
        titleWrap.setOpaque(false);
        GridBagConstraints c = new GridBagConstraints();
        c.anchor = GridBagConstraints.WEST;
        c.weightx = 1;
        titleWrap.add(routesTitle, c);
        JButton help = Ui.iconButton("circle-help", ctx.m("tooltip.install.guide"), false,
                () -> OeDialog.info(ctx, ctx.m("modal.install.ca"), ctx.plain("app.proxy.ca.guide",
                        ProxyRuntime.caCert() == null ? "-" : ProxyRuntime.caCert().toAbsolutePath())));
        p.add(Ui.header(titleWrap, btnSaveMerged, help), BorderLayout.NORTH);

        JLabel empty = new JLabel(ctx.m("proxy.config.empty"), SwingConstants.CENTER);
        empty.setForeground(Ui.MUTED);
        mergedCards.setBackground(Color.WHITE);
        leftOut.setEditable(false);
        leftOut.setFocusable(false);
        leftOut.setLineWrap(true);
        leftOut.setWrapStyleWord(true);
        leftOut.setFont(Ui.font(Font.PLAIN, 12f));
        leftOut.setBackground(Ui.WARN_BG);
        leftOut.setForeground(Ui.WARN_TEXT);
        leftOut.setBorder(Ui.pad(8, 14, 8, 14));
        leftOut.setToolTipText(ctx.m("app.proxy.left.out.tooltip"));
        JPanel routes = new JPanel(new BorderLayout());
        routes.add(leftOut, BorderLayout.NORTH);
        routes.add(merged.scroll, BorderLayout.CENTER);
        mergedCards.add(routes, "merged");
        mergedCards.add(empty, "empty");
        p.add(mergedCards, BorderLayout.CENTER);

        JPanel meta = Ui.meta();
        meta.add(proxyStatus, BorderLayout.WEST);
        p.add(meta, BorderLayout.SOUTH);
        ctx.listen(ProxyRuntime::onChange, this::showProxyStatus);
        // The hosts profiles and the SSL proxy decide too, and both change on other screens.
        ctx.listen(ProxyRuntime::onRoutesChange, this::showMerged);
        showProxyStatus();
        return p;
    }

    private void showProxyStatus() {
        switch (ProxyRuntime.state()) {
            case STARTING -> {
                proxyStatus.setText(ctx.m("app.proxy.status.starting"));
                proxyStatus.setForeground(Ui.MUTED);
                proxyStatus.setToolTipText(null);
            }
            case RUNNING -> {
                proxyStatus.setText(ctx.m("app.proxy.status.running", ProxyRuntime.port()));
                proxyStatus.setForeground(new Color(0x3a6b1a));
                proxyStatus.setToolTipText(null);
            }
            case FAILED -> {
                proxyStatus.setText(ctx.m("app.proxy.status.failed"));
                proxyStatus.setForeground(Ui.DANGER);
                proxyStatus.setToolTipText(Ui.plain(ProxyRuntime.error()));
            }
        }
    }

    // ── Validation (Vhosts.problems; ItemPanel marks the line) ─────

    /** "Line N: why", as the hosts screen words its problems. */
    private String message(Vhosts.Problem p) {
        String why = p.key() == null ? p.detail() : ctx.m(p.key(), p.detail());
        return ctx.m("app.proxy.problem.line", String.valueOf(p.line() + 1), why);
    }

    // ── Merge ───────────────────────────────────────────────────

    private List<Store.Item> selected() {
        return ctx.read(() -> ctx.rawStore().selected(Store.Kind.VHOSTS));
    }

    private void showMerged() {
        List<Store.Item> sel = selected();
        boolean has = !sel.isEmpty();
        ((CardLayout) mergedCards.getLayout()).show(mergedCards, has ? "merged" : "empty");
        routesTitle.setForeground(has ? new Color(0xe53e3e) : Ui.MUTED);
        btnSaveMerged.setEnabled(sel.size() >= 2);
        ServedVhosts served = ServedVhosts.of(ctx.rawStore());
        leftOut.setVisible(!served.leftOut().isEmpty());
        leftOut.setText(ctx.m("app.proxy.left.out", String.join(", ", served.leftOut())));
        merged.setText(served.yaml());
    }

    /** Stores the selected vhosts merged (placeholders kept) as a new vhost. */
    private void saveMerged() {
        List<Store.Item> sel = selected();
        if (sel.size() < 2) return;
        items.addMerged(String.join(" + ", sel.stream().map(v -> v.name).toList()),
                Vhosts.merge(sel.stream().map(i -> i.content).toList()));
    }

    /** Re-reads everything from the store (after an import). */
    void reloadAll() {
        items.reloadAll();
    }

    /** Shows vhosts changed outside the screen (the AI tools); the open vhost stays open. */
    void reloadFromStore() {
        items.reloadFromStore();
    }

    public void flush() {
        items.flush();
    }
}
